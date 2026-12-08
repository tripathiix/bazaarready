package com.bazaarready.site;

import com.bazaarready.claude.ClaudeClient;
import com.bazaarready.common.Languages;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builder screens in any language. The eight hand-checked languages ship with the page; for any other,
 * the page sends its English words here and gets them back translated by Claude.
 *
 * <p>The result is stored under the language and a hash of the English, so each language is translated
 * once per version of the page, and a request with different English can never change what others see.
 * The translation must keep the exact shape of the English and every {placeholder}; any part that doesn't
 * falls back to English. Requests are size-limited and count against the AI rate limits and daily cap.
 */
@RestController
public class UiStringsController {

    private static final Logger log = LoggerFactory.getLogger(UiStringsController.class);
    private static final int MAX_BYTES = 60_000;
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{[a-zA-Z]+\\}");
    /** Translation calls wait on Claude, not the CPU, so they get their own pool instead of the small shared one. */
    private static final java.util.concurrent.ExecutorService WORKERS = java.util.concurrent.Executors.newFixedThreadPool(16, r -> {
        Thread t = new Thread(r, "translate");
        t.setDaemon(true);
        return t;
    });

    private final ClaudeClient claude;
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;

    UiStringsController(ClaudeClient claude, ObjectMapper json, JdbcTemplate jdbc) {
        this.claude = claude;
        this.json = json;
        this.jdbc = jdbc;
    }

    @PostMapping("/api/ui-strings/{code}")
    ResponseEntity<JsonNode> translate(@PathVariable String code, @RequestBody String english,
                                       @RequestParam(defaultValue = "ui") String kind) throws Exception {
        // "site" = a shop's own page read by a visitor in their language: stricter about prices and names.
        boolean site = "site".equals(kind);
        Languages.Language language = Languages.of(code);
        if (!code.matches(Languages.CODE_PATTERN) || (language.code().equals("en") && !code.equals("en"))) {
            return ResponseEntity.badRequest().build();
        }
        byte[] bytes = english.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) {
            return ResponseEntity.status(413).build();
        }
        JsonNode source = json.readTree(english);
        if (!source.isObject()) {
            return ResponseEntity.badRequest().build();
        }
        if (allTextArrays(source)) {
            return ResponseEntity.ok(translateLines(source, language, site));
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        if (site) {
            digest.update("site:".getBytes(StandardCharsets.UTF_8)); // kept apart from builder translations
        }
        String hash = HexFormat.of().formatHex(digest.digest(bytes));
        List<String> stored = jdbc.queryForList("select strings from ui_strings where language = ? and hash = ?", String.class, code, hash);
        if (!stored.isEmpty()) {
            return ResponseEntity.ok(json.readTree(stored.get(0)));
        }

        // Each part of the page is translated in parallel, so a new language is ready in seconds, not a minute.
        ObjectNode result = json.createObjectNode();
        List<String> keys = new ArrayList<>();
        List<CompletableFuture<JsonNode>> parts = new ArrayList<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = source.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> part = it.next();
            keys.add(part.getKey());
            parts.add(CompletableFuture.supplyAsync(() -> translatePart(part.getValue(), language, site), WORKERS));
        }
        boolean complete = true;
        for (int i = 0; i < keys.size(); i++) {
            JsonNode english0 = source.get(keys.get(i));
            JsonNode translated = parts.get(i).join();
            if (translated == null) {
                complete = false;
            }
            result.set(keys.get(i), merge(english0, translated));
        }
        if (complete) {
            jdbc.update("insert into ui_strings (language, hash, strings) values (?, ?, ?) on conflict do nothing",
                    code, hash, result.toString());
        }
        return ResponseEntity.ok(result);
    }

    /** True when every part is a list of plain strings: the shape pages send, which can be cached line by line. */
    private static boolean allTextArrays(JsonNode source) {
        if (source.isEmpty()) {
            return false;
        }
        for (JsonNode part : (Iterable<JsonNode>) source::elements) {
            if (!part.isArray()) {
                return false;
            }
            for (JsonNode line : part) {
                if (!line.isTextual()) {
                    return false;
                }
            }
        }
        return true;
    }

    private static String lineHash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Translates a page line by line: lines translated before (on any page) come from the database at once,
     * and only the new ones go to Claude, in parallel parts of 30. Same reply shape as the request.
     */
    private ObjectNode translateLines(JsonNode source, Languages.Language language, boolean site) {
        String kind = site ? "site" : "ui";
        String code = language.code();
        Map<String, String> known = new java.util.HashMap<>();
        java.util.LinkedHashSet<String> unique = new java.util.LinkedHashSet<>();
        source.elements().forEachRemaining(part -> part.forEach(line -> unique.add(line.asText())));
        Map<String, String> byHash = new java.util.HashMap<>();
        unique.forEach(t -> byHash.put(lineHash(t), t));
        jdbc.query("select hash, translated from ui_string_line where language = ? and kind = ? and hash = any (?)",
                rs -> {
                    String text = byHash.get(rs.getString(1).trim());
                    if (text != null) {
                        known.put(text, rs.getString(2));
                    }
                }, code, kind, byHash.keySet().toArray(new String[0]));

        List<String> missing = unique.stream().filter(t -> !known.containsKey(t)).toList();
        List<CompletableFuture<Void>> jobs = new ArrayList<>();
        // Small parts, all at once: a new page is ready in about the time of one short Claude reply.
        for (int i = 0; i < missing.size(); i += 15) {
            List<String> chunk = missing.subList(i, Math.min(missing.size(), i + 15));
            jobs.add(CompletableFuture.runAsync(() -> {
                ArrayNode english = json.createArrayNode();
                chunk.forEach(english::add);
                JsonNode translated = translatePart(english, language, site);
                JsonNode merged = merge(english, translated);
                for (int k = 0; k < chunk.size(); k++) {
                    String out = merged.get(k).asText();
                    boolean got = translated != null && translated.isArray() && k < translated.size()
                            && out.equals(translated.get(k).asText());
                    synchronized (known) {
                        known.put(chunk.get(k), out);
                    }
                    if (got) {
                        jdbc.update("insert into ui_string_line (language, kind, hash, translated) values (?, ?, ?, ?) on conflict do nothing",
                                code, kind, lineHash(chunk.get(k)), out);
                    }
                }
            }, WORKERS));
        }
        jobs.forEach(CompletableFuture::join);

        ObjectNode result = json.createObjectNode();
        source.fields().forEachRemaining(e -> {
            ArrayNode out = result.putArray(e.getKey());
            e.getValue().forEach(line -> out.add(known.getOrDefault(line.asText(), line.asText())));
        });
        return result;
    }

    /**
     * Translates a shop page's words the way a visitor's browser asks for them (kind=site): in parts of 30,
     * keeping prices, names and numbers. Used by AI test customers, who cannot run the page's script. Words
     * that could not be translated come back unchanged.
     */
    public Map<String, String> translateSiteTexts(String code, List<String> texts) throws Exception {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        List<String> unique = texts.stream().map(String::trim).filter(t -> !t.isEmpty()).distinct().limit(300).toList();
        if (unique.isEmpty()) {
            return out;
        }
        ObjectNode parts = json.createObjectNode();
        for (int i = 0; i < unique.size(); i += 30) {
            ArrayNode part = parts.putArray("p" + (i / 30));
            unique.subList(i, Math.min(unique.size(), i + 30)).forEach(part::add);
        }
        ResponseEntity<JsonNode> response = translate(code, parts.toString(), "site");
        JsonNode result = response.getBody();
        for (int i = 0; i < unique.size(); i++) {
            JsonNode got = result == null ? null : result.path("p" + (i / 30)).path(i % 30);
            out.put(unique.get(i), got != null && got.isTextual() && !got.asText().isBlank() ? got.asText() : unique.get(i));
        }
        return out;
    }

    private JsonNode translatePart(JsonNode english, Languages.Language language, boolean site) {
        String system = site ? SITE_PROMPT.formatted(language.englishName()) : """
                You translate the words on a website builder for small businesses and creators. Translate every \
                text value in the JSON into %s, in its usual script, short and natural, the way apps in that \
                language word things. Keep the JSON keys and structure exactly. Keep placeholders such as {name} \
                and {items}, brand names (BazaarReady, WhatsApp, Instagram), emoji, prices and phone numbers as \
                they are; you may change currency and place names in examples to ones that suit the language. \
                Reply with the JSON only.
                """.formatted(language.englishName());
        try {
            // Every part goes in wrapped as {"v": ...}, so a single sentence comes back as JSON too.
            ObjectNode wrapped = json.createObjectNode();
            wrapped.set("v", english);
            String reply = claude.createText(ClaudeClient.Feature.UI_TRANSLATE, ClaudeClient.FAST_MODEL, 8000, system, wrapped.toString());
            int start = reply.indexOf('{');
            int end = reply.lastIndexOf('}');
            return json.readTree(reply.substring(start, end + 1)).get("v");
        } catch (Exception e) {
            log.warn("UI translation into {} failed: {}", language.code(), e.getMessage());
            return null;
        }
    }

    /** For a small business's own page: nothing about the business itself may change. */
    private static final String SITE_PROMPT = """
            You translate the words on a small business's own website for a visitor who reads %s. Translate             every text value in the JSON into that language, in its usual script, short and natural. Keep the             JSON keys and structure exactly. Never change prices, amounts, currency symbols, quantities,             phone numbers, email addresses, street addresses, dates, times, the business's name, people's             names, brand names or emoji: copy them exactly as they are. Keep placeholders such as {name}.             Do translate units and short labels ("each", "per kg", "per month") and product names made of ordinary words (in Hindi, "Tote bag" becomes "टोट बैग"). Text already in that language stays as it is. Reply with the JSON only.
            """;

    private static int index(String s, char c) {
        int i = s.indexOf(c);
        return i < 0 ? Integer.MAX_VALUE : i;
    }

    /** Takes the translation where it matches the English shape and keeps its placeholders; English elsewhere. */
    private JsonNode merge(JsonNode english, JsonNode translated) {
        if (english.isTextual()) {
            if (translated != null && translated.isTextual() && !translated.asText().isBlank()
                    && placeholders(english.asText()).equals(placeholders(translated.asText()))) {
                return translated;
            }
            return english;
        }
        if (english.isArray()) {
            ArrayNode out = json.createArrayNode();
            for (int i = 0; i < english.size(); i++) {
                out.add(merge(english.get(i), translated != null && translated.isArray() && i < translated.size() ? translated.get(i) : null));
            }
            return out;
        }
        if (english.isObject()) {
            ObjectNode out = json.createObjectNode();
            english.fields().forEachRemaining(e -> out.set(e.getKey(),
                    merge(e.getValue(), translated != null && translated.isObject() ? translated.get(e.getKey()) : null)));
            return out;
        }
        return english;
    }

    private static List<String> placeholders(String text) {
        List<String> found = new ArrayList<>();
        Matcher m = PLACEHOLDER.matcher(text);
        while (m.find()) {
            found.add(m.group());
        }
        found.sort(String::compareTo);
        return found;
    }
}
