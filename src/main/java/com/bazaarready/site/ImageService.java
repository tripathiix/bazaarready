package com.bazaarready.site;

import com.bazaarready.claude.ClaudeClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Pictures for generated sites. An owner's own upload always wins; otherwise a free stock photo is
 * used, found with search words the agent chose; otherwise the page shows a coloured letter tile.
 * Stock photos come from Pexels when a key is set, and from Wikimedia Commons (no key needed)
 * otherwise. Each search is made once and stored.
 */
@Service
public class ImageService {

    private static final Logger log = LoggerFactory.getLogger(ImageService.class);

    /** Largest upload accepted, in bytes. */
    public static final int MAX_UPLOAD = 3 * 1024 * 1024;

    /** Wikimedia asks automated clients to identify themselves. */
    private static final String USER_AGENT = "BazaarReady/0.1 (hackathon prototype; https://github.com/tripathiix/bazaarready)";

    /**
     * Licences a Commons photo may have to be used here: CC0, public domain, or plain CC BY (any
     * version). CC BY-NC is excluded because sites are commercial; BY-SA and BY-ND are excluded too.
     */
    private static final java.util.regex.Pattern ALLOWED_LICENCE = java.util.regex.Pattern.compile(
            "cc0( 1\\.0)?|public domain|pd(-[a-z0-9.-]+)?|cc[ -]by( [0-9.]+)?", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** A picture ready for a page. Credit fields are empty for an owner's own photo. */
    public record Picture(String url, String photographer, String photographerUrl, String pageUrl,
                          String source, String licence, String licenceUrl) {
        public boolean isStock() {
            return source != null;
        }
    }

    public record Upload(String contentType, byte[] data) {
    }

    private record Found(String imageUrl, String thumbUrl, String photographer, String photographerUrl, String pageUrl,
                         String source, String licence, String licenceUrl) {
    }

    private final JdbcTemplate jdbc;
    private final RestClient pexels;
    private final RestClient commons;
    private final RestClient openverse;
    /** For downloading a chosen photo from wherever Openverse found it; follows redirects. */
    private final RestClient web;
    private final String pexelsKey;
    private final ClaudeClient claude;
    private final ObjectMapper json;

    ImageService(JdbcTemplate jdbc, RestClient.Builder builder, @Value("${bazaarready.pexels.api-key:}") String pexelsKey,
                 ClaudeClient claude, ObjectMapper json) {
        this.jdbc = jdbc;
        this.claude = claude;
        this.json = json;
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory();
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.pexels = builder.clone().baseUrl("https://api.pexels.com").requestFactory(factory).build();
        this.commons = builder.clone().baseUrl("https://commons.wikimedia.org").requestFactory(factory)
                .defaultHeader("User-Agent", USER_AGENT).build();
        this.pexelsKey = pexelsKey == null ? "" : pexelsKey.trim();
        JdkClientHttpRequestFactory following = new JdkClientHttpRequestFactory(java.net.http.HttpClient.newBuilder()
                .followRedirects(java.net.http.HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(10)).build());
        following.setReadTimeout(Duration.ofSeconds(20));
        this.openverse = builder.clone().baseUrl("https://api.openverse.org").requestFactory(following)
                .defaultHeader("User-Agent", USER_AGENT).build();
        this.web = builder.clone().requestFactory(following).defaultHeader("User-Agent", USER_AGENT).build();
    }

    /** Looks up any searches not seen before. Called when the agent saves a profile. */
    public void ensure(Collection<String> queries) {
        Set<String> wanted = new LinkedHashSet<>();
        for (String query : queries) {
            String q = normalise(query);
            if (q != null) {
                wanted.add(q);
            }
        }
        for (String query : wanted) {
            Integer known = jdbc.queryForObject("select count(*) from stock_photo where query = ?", Integer.class, query);
            if (known != null && known > 0) {
                continue;
            }
            try {
                Optional<Found> found = pexelsKey.isEmpty() ? searchOpenverseSafely(query).or(() -> searchCommons(query)) : searchPexels(query);
                store(query, found.orElse(null));
            } catch (Exception e) {
                // Not stored, so the next save tries again.
                log.warn("Stock photo search for '{}' failed: {}", query, e.getMessage());
            }
        }
    }

    private Optional<Found> searchPexels(String query) {
        JsonNode body = pexels.get()
                .uri(uri -> uri.path("/v1/search").queryParam("query", query).queryParam("per_page", 1)
                        .queryParam("orientation", "landscape").build())
                .header("Authorization", pexelsKey)
                .retrieve()
                .body(JsonNode.class);
        JsonNode photo = body == null ? null : body.path("photos").path(0);
        if (photo == null || photo.isMissingNode()) {
            return Optional.empty();
        }
        return Optional.of(new Found(photo.path("src").path("large").asText(), photo.path("src").path("medium").asText(),
                photo.path("photographer").asText(), photo.path("photographer_url").asText(), photo.path("url").asText(),
                "Pexels", null, null));
    }

    /**
     * Searches Wikimedia Commons for a photo under a free licence that allows commercial use.
     * Results are ranked by how many of the search words appear in the file's title, so "gaming
     * mouse" prefers a photo titled "Gaming mouse.jpg" over an unrelated one. If nothing is found,
     * the search is retried with fewer words: "large gaming mousepad" becomes "gaming mousepad",
     * then "mousepad".
     */
    /** Words that describe how something looks rather than what it is; they mislead a title search. */
    private static final java.util.Set<String> STYLE_WORDS = java.util.Set.of("rgb", "neon", "dark", "light", "black", "white",
            "red", "blue", "green", "pink", "gold", "golden", "large", "small", "big", "mini", "modern", "premium", "luxury",
            "cozy", "colorful", "colourful", "bright", "aesthetic", "beautiful", "elegant", "fresh", "handmade", "homemade");

    private Optional<Found> searchCommons(String query) {
        String[] words = java.util.Arrays.stream(query.split(" ")).filter(w -> !STYLE_WORDS.contains(w)).toArray(String[]::new);
        if (words.length == 0) {
            words = query.split(" ");
        }
        for (int start = 0; start < words.length; start++) {
            String attempt = String.join(" ", java.util.Arrays.copyOfRange(words, start, words.length));
            Optional<Found> found = searchCommonsOnce(attempt);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    private Optional<Found> searchCommonsOnce(String query) {
        JsonNode body = commons.get()
                .uri(uri -> uri.path("/w/api.php")
                        .queryParam("action", "query").queryParam("format", "json")
                        .queryParam("generator", "search").queryParam("gsrnamespace", 6).queryParam("gsrlimit", 25)
                        .queryParam("gsrsearch", query + " filetype:bitmap -logo -icon -diagram -map -drawing")
                        .queryParam("prop", "imageinfo").queryParam("iiprop", "url|size|mime|extmetadata")
                        .queryParam("iiurlwidth", 1200)
                        .build())
                .retrieve()
                .body(JsonNode.class);
        JsonNode pages = body == null ? null : body.path("query").path("pages");
        if (pages == null || !pages.isObject()) {
            return Optional.empty();
        }
        List<String> wanted = java.util.Arrays.stream(query.split(" ")).filter(w -> w.length() > 2).toList();
        List<Map.Entry<Double, JsonNode>> candidates = new ArrayList<>();
        for (JsonNode page : (Iterable<JsonNode>) pages::elements) {
            JsonNode info = page.path("imageinfo").path(0);
            JsonNode meta = info.path("extmetadata");
            String mime = info.path("mime").asText();
            int width = info.path("width").asInt();
            int height = info.path("height").asInt();
            String licence = meta.path("LicenseShortName").path("value").asText("").trim();
            boolean nonFree = "true".equalsIgnoreCase(meta.path("NonFree").path("value").asText(""));
            if (nonFree || !ALLOWED_LICENCE.matcher(licence).matches() || width < 500 || height < 300
                    || !(mime.equals("image/jpeg") || mime.equals("image/png"))) {
                continue;
            }
            String title = page.path("title").asText("").toLowerCase(Locale.ROOT);
            long hits = wanted.stream().filter(w -> title.contains(w) || title.contains(w.replaceAll("s$", ""))).count();
            String noun = wanted.isEmpty() ? "" : wanted.get(wanted.size() - 1);
            if (!noun.isEmpty() && !title.contains(noun) && !title.contains(noun.replaceAll("s$", ""))) {
                continue; // the main object is not in the title, so the photo is probably about something else
            }
            double score = 20 + (hits - 1) * 5.0
                    + (width >= height ? 2 : 0)
                    + Math.max(0, 25 - page.path("index").asInt(25)) / 10.0;
            candidates.add(Map.entry(score, page));
        }
        candidates.sort(Comparator.comparing((Map.Entry<Double, JsonNode> e) -> e.getKey()).reversed());
        List<JsonNode> top = candidates.stream().limit(6).map(Map.Entry::getValue).toList();
        if (top.isEmpty()) {
            return Optional.empty();
        }
        JsonNode best = pickByEye(query, top);
        if (best == null) {
            return Optional.empty();
        }
        JsonNode info = best.path("imageinfo").path(0);
        JsonNode meta = info.path("extmetadata");
        String url = info.path("thumburl").asText(info.path("url").asText());
        String artist = plainText(meta.path("Artist").path("value").asText(""));
        return Optional.of(new Found(url, url, artist.isEmpty() ? "Unknown author" : artist, null,
                info.path("descriptionurl").asText(), "Wikimedia Commons",
                meta.path("LicenseShortName").path("value").asText(""), meta.path("LicenseUrl").path("value").asText(null)));
    }

    private static final String PICK_SYSTEM = """
            You choose photos for a small business's website. You are shown numbered photos and told what
            the photo should show. Score each photo from 0 to 10 for how well it would work on the website:
            10 = the thing is clearly the main subject in a good, clear photo; 6 = recognisably the thing, fine
            to use; 3 = the thing is there but small, odd, or antique/museum-like when an everyday product
            is meant; 0 = a different thing, a drawing, a document, or unsuitable for a shop.
            Score 3 or less for photos that are old, black-and-white, blurry, dark, heavily watermarked,
            or that clearly show a different country or culture than the search words name (for example a
            European castle for "udaipur city palace"). Prefer bright, modern photos a business would choose.
            Reply with only JSON: {"scores": [<one number per photo, in order>]}
            """;


    /**
     * Shows the candidate photos to Claude and keeps only one that really shows the thing. Returns
     * null when none is good enough. If Claude can't be reached, the best-ranked photo is used.
     */
    private JsonNode pickByEye(String query, List<JsonNode> top) {
        List<byte[]> images = new ArrayList<>();
        for (JsonNode page : top) {
            images.add(smallCopy(page.path("imageinfo").path(0).path("thumburl").asText("")));
        }
        int pick = pickIndex(query, images);
        return pick == PICK_UNCHECKED ? top.get(0) : pick < 0 ? null : top.get(pick);
    }

    /** Returned by pickIndex when Claude could not look, so the best-ranked photo is used. */
    private static final int PICK_UNCHECKED = -2;

    /**
     * Shows the photos (null entries are skipped) to Claude and returns the index of the best one that
     * really shows the thing, -1 when none is good enough, or PICK_UNCHECKED if Claude can't be reached.
     */
    private int pickIndex(String query, List<byte[]> images) {
        if (!claude.isConfigured()) {
            return PICK_UNCHECKED;
        }
        try {
            ArrayNode messages = json.createArrayNode();
            ObjectNode user = messages.addObject();
            user.put("role", "user");
            ArrayNode content = user.putArray("content");
            List<Integer> shown = new ArrayList<>();
            for (int i = 0; i < images.size(); i++) {
                byte[] bytes = images.get(i);
                if (bytes == null) {
                    continue;
                }
                shown.add(i);
                content.addObject().put("type", "text").put("text", "Photo " + shown.size() + ":");
                ObjectNode image = content.addObject();
                image.put("type", "image");
                image.putObject("source").put("type", "base64").put("media_type", isPng(bytes) ? "image/png" : "image/jpeg")
                        .put("data", java.util.Base64.getEncoder().encodeToString(bytes));
            }
            if (shown.isEmpty()) {
                return -1;
            }
            content.addObject().put("type", "text").put("text", "The photo must show: " + query);
            JsonNode response = claude.createMessage(ClaudeClient.Feature.PHOTO_PICK, ClaudeClient.FAST_MODEL, 2000, PICK_SYSTEM, null, messages);
            StringBuilder reply = new StringBuilder();
            for (JsonNode block : response.path("content")) {
                reply.append(block.path("text").asText(""));
            }
            String text = reply.toString();
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[([0-9 ,.]*)]").matcher(text);
            int pick = 0;
            int bestScore = 0;
            if (m.find()) {
                String[] parts = m.group(1).split(",");
                for (int i = 0; i < parts.length && i < shown.size(); i++) {
                    try {
                        int score = (int) Math.round(Double.parseDouble(parts[i].trim()));
                        if (score > bestScore) {
                            bestScore = score;
                            pick = i + 1;
                        }
                    } catch (NumberFormatException ignored) {
                        // skip a malformed score
                    }
                }
            }
            if (bestScore < 6) {
                pick = 0;
            }
            log.info("Photo check for '{}': {} (scores {})", query, pick == 0 ? "none good enough" : "picked " + pick, text.trim());
            return pick >= 1 && pick <= shown.size() ? shown.get(pick - 1) : -1;
        } catch (Exception e) {
            log.warn("Photo check for '{}' failed, using the best-ranked photo: {}", query, e.getMessage());
            return PICK_UNCHECKED;
        }
    }

    // ---- Openverse ----

    /** Thrown when Openverse says we have asked too often; the search is tried again later. */
    private static class OpenverseBusy extends RuntimeException {
    }

    private Optional<Found> searchOpenverseSafely(String query) {
        try {
            return searchOpenverse(query);
        } catch (OpenverseBusy e) {
            return Optional.empty();
        } catch (Exception e) {
            log.warn("Openverse search for '{}' failed: {}", query, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Searches Openverse (openly licensed photos from Flickr, Wikimedia and other collections) for photos
     * whose licence allows use on a business's site: CC0, public domain or CC BY. Claude picks one that
     * really shows the thing, and the photo is copied here so pages never depend on the original host.
     */
    private Optional<Found> searchOpenverse(String query) {
        JsonNode body;
        try {
            body = openverse.get()
                    .uri(uri -> uri.path("/v1/images/").queryParam("q", query).queryParam("license", "cc0,pdm,by")
                            .queryParam("page_size", 20).queryParam("mature", "false").build())
                    .retrieve().body(JsonNode.class);
        } catch (org.springframework.web.client.HttpClientErrorException.TooManyRequests e) {
            throw new OpenverseBusy();
        }
        List<JsonNode> candidates = new ArrayList<>();
        for (JsonNode r : body == null ? json.createArrayNode() : body.path("results")) {
            String type = r.path("filetype").asText("").toLowerCase(Locale.ROOT);
            int width = r.path("width").asInt(0);
            int height = r.path("height").asInt(0);
            if (!(type.isEmpty() || type.equals("jpg") || type.equals("jpeg") || type.equals("png"))) {
                continue;
            }
            if ((width > 0 && width < 600) || (height > 0 && height < 400)) {
                continue;
            }
            candidates.add(r);
            if (candidates.size() == 6) {
                break;
            }
        }
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        List<byte[]> thumbs = new ArrayList<>();
        for (JsonNode r : candidates) {
            thumbs.add(download(r.path("thumbnail").asText(""), 4_000_000));
        }
        int pick = pickIndex(query, thumbs);
        if (pick == PICK_UNCHECKED) {
            pick = 0;
        }
        if (pick < 0) {
            return Optional.empty();
        }
        JsonNode chosen = candidates.get(pick);
        byte[] full = download(chosen.path("url").asText(""), 25_000_000);
        byte[] source = full != null ? full : thumbs.get(pick);
        byte[] big = shrink(source, 1600);
        byte[] small = shrink(source, 640);
        if (big == null || small == null) {
            return Optional.empty();
        }
        String key = photoKey(query);
        jdbc.update("""
                insert into stock_photo_file (key, full_image, thumb) values (?, ?, ?)
                on conflict (key) do update set full_image = excluded.full_image, thumb = excluded.thumb, created_at = now()
                """, key, big, small);
        String creator = chosen.path("creator").asText("").trim();
        String licence = licenceName(chosen.path("license").asText(""), chosen.path("license_version").asText(""));
        return Optional.of(new Found("/stock-photo/" + key, "/stock-photo/" + key + "?size=thumb",
                creator.isEmpty() ? "Unknown author" : (creator.length() > 60 ? creator.substring(0, 57) + "..." : creator),
                emptyToNull(chosen.path("creator_url").asText("")), emptyToNull(chosen.path("foreign_landing_url").asText("")),
                "Openverse", licence, emptyToNull(chosen.path("license_url").asText(""))));
    }

    private static String emptyToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static String licenceName(String code, String version) {
        return switch (code.toLowerCase(Locale.ROOT)) {
            case "cc0" -> "CC0";
            case "pdm" -> "Public domain";
            default -> ("CC " + code.toUpperCase(Locale.ROOT) + (version.isBlank() ? "" : " " + version)).trim();
        };
    }

    private static String photoKey(String query) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(query.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d).substring(0, 32);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Downloads a picture, or null if it fails, is too big, or is not a JPEG or PNG. */
    private byte[] download(String url, int maxBytes) {
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
            return null;
        }
        try {
            byte[] bytes = web.get().uri(java.net.URI.create(url)).retrieve().body(byte[].class);
            return bytes != null && bytes.length > 0 && bytes.length < maxBytes && (isJpeg(bytes) || isPng(bytes)) ? bytes : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** A JPEG copy no wider than maxWidth, or null if the picture can't be read. */
    private static byte[] shrink(byte[] bytes, int maxWidth) {
        if (bytes == null) {
            return null;
        }
        try {
            java.awt.image.BufferedImage in = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes));
            if (in == null) {
                return null;
            }
            int w = Math.min(maxWidth, in.getWidth());
            int h = (int) Math.round(in.getHeight() * (w / (double) in.getWidth()));
            java.awt.image.BufferedImage out = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D g = out.createGraphics();
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING, java.awt.RenderingHints.VALUE_RENDER_QUALITY);
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, w, h);
            g.drawImage(in, 0, 0, w, h, null);
            g.dispose();
            java.io.ByteArrayOutputStream outBytes = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageWriter writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next();
            javax.imageio.ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(0.84f);
            try (javax.imageio.stream.ImageOutputStream ios = javax.imageio.ImageIO.createImageOutputStream(outBytes)) {
                writer.setOutput(ios);
                writer.write(null, new javax.imageio.IIOImage(out, null, null), param);
            } finally {
                writer.dispose();
            }
            return outBytes.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    /** A stored Openverse photo, full size or thumbnail. */
    public Optional<byte[]> stockFile(String key, boolean thumb) {
        if (!key.matches("[0-9a-f]{32}")) {
            return Optional.empty();
        }
        return jdbc.query("select " + (thumb ? "thumb" : "full_image") + " from stock_photo_file where key = ?",
                rs -> rs.next() ? Optional.of(rs.getBytes(1)) : Optional.<byte[]>empty(), key);
    }

    /**
     * Tries Openverse once for searches answered by Wikimedia Commons (or not found) before Openverse was
     * added, replacing the old photo only when Openverse has a good one. Runs in the background, a few
     * seconds apart, and stops for now if Openverse asks us to slow down.
     */
    public void upgradeLater(Collection<String> queries) {
        if (!pexelsKey.isEmpty()) {
            return;
        }
        Set<String> wanted = new LinkedHashSet<>();
        for (String q : queries) {
            String n = normalise(q);
            if (n != null) {
                wanted.add(n);
            }
        }
        background.submit(() -> {
            for (String query : wanted) {
                Boolean tried = jdbc.query("select openverse_tried from stock_photo where query = ?",
                        rs -> rs.next() ? rs.getBoolean(1) : null, query);
                if (tried == null || tried) {
                    continue;
                }
                try {
                    Optional<Found> found = searchOpenverse(query);
                    jdbc.update("update stock_photo set openverse_tried = true where query = ?", query);
                    found.ifPresent(f -> jdbc.update("""
                            update stock_photo set found = true, image_url = ?, thumb_url = ?, photographer = ?, photographer_url = ?,
                                   page_url = ?, source = ?, licence = ?, licence_url = ?, fetched_at = now() where query = ?
                            """, f.imageUrl(), f.thumbUrl(), f.photographer(), f.photographerUrl(), f.pageUrl(), f.source(),
                            f.licence(), f.licenceUrl(), query));
                    Thread.sleep(3000);
                } catch (OpenverseBusy e) {
                    log.info("Openverse asked us to slow down; photo upgrades will continue later");
                    return;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    log.warn("Openverse upgrade for '{}' failed: {}", query, e.getMessage());
                }
            }
        });
    }

    private static boolean isJpeg(byte[] b) {
        return b.length > 2 && (b[0] & 0xff) == 0xff && (b[1] & 0xff) == 0xd8;
    }

    private static boolean isPng(byte[] b) {
        return b.length > 4 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G';
    }

    /** Downloads a small version of a Commons photo for checking. */
    private byte[] smallCopy(String thumbUrl) {
        if (thumbUrl.isEmpty()) {
            return null;
        }
        String small = thumbUrl.replaceFirst("/\\d+px-", "/500px-");
        for (String url : List.of(small, thumbUrl)) {
            try {
                byte[] bytes = commons.get().uri(java.net.URI.create(url)).retrieve().body(byte[].class);
                if (bytes != null && bytes.length > 0 && bytes.length < 4_000_000 && (isJpeg(bytes) || isPng(bytes))) {
                    return bytes;
                }
            } catch (Exception e) {
                // try the next size
            }
        }
        return null;
    }

    private final java.util.Map<String, Long> recentlyTried = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ExecutorService background = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "photo-search");
        t.setDaemon(true);
        return t;
    });

    /**
     * Looks up missing photos in the background when a page is shown, so older sites and failed
     * searches fill in by themselves. Each search is tried at most once an hour.
     */
    public void ensureLater(Collection<String> queries) {
        long now = System.currentTimeMillis();
        List<String> due = new java.util.ArrayList<>();
        for (String query : queries) {
            String q = normalise(query);
            if (q != null && now - recentlyTried.getOrDefault(q, 0L) > 3_600_000L) {
                recentlyTried.put(q, now);
                due.add(q);
            }
        }
        if (!due.isEmpty()) {
            background.submit(() -> {
                jdbc.update("delete from stock_photo where not found and query = any (?)",
                        (Object) due.toArray(new String[0]));
                ensure(due);
            });
        }
    }

    private void store(String query, Found found) {
        if (found == null) {
            jdbc.update("insert into stock_photo (query, found, openverse_tried) values (?, false, true) on conflict (query) do nothing", query);
            return;
        }
        jdbc.update("""
                insert into stock_photo (query, found, image_url, thumb_url, photographer, photographer_url, page_url,
                                         source, licence, licence_url, openverse_tried)
                values (?, true, ?, ?, ?, ?, ?, ?, ?, ?, true) on conflict (query) do nothing
                """,
                query, found.imageUrl(), found.thumbUrl(), found.photographer(), found.photographerUrl(), found.pageUrl(),
                found.source(), found.licence(), found.licenceUrl());
    }

    /** The picture for one offering (or, with an empty name, the banner). */
    public Optional<Picture> resolve(UUID businessId, String itemName, String query, boolean thumbnail) {
        List<UUID> uploads = jdbc.queryForList("select id from item_photo where business_id = ? and item_name = ?",
                UUID.class, businessId, itemName == null ? "" : itemName);
        if (!uploads.isEmpty()) {
            return Optional.of(new Picture("/media/" + uploads.get(0), null, null, null, null, null, null));
        }
        String q = normalise(query);
        if (q == null) {
            return Optional.empty();
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select image_url, thumb_url, photographer, photographer_url, page_url, source, licence, licence_url
                from stock_photo where query = ? and found
                """, q);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = rows.get(0);
        String url = (String) row.get(thumbnail ? "thumb_url" : "image_url");
        return Optional.of(new Picture(url, (String) row.get("photographer"), (String) row.get("photographer_url"),
                (String) row.get("page_url"), (String) row.get("source"), (String) row.get("licence"),
                (String) row.get("licence_url")));
    }

    /** Stores an owner's photo for an offering, replacing any earlier one. */
    public void saveUpload(UUID businessId, String itemName, String contentType, byte[] data) {
        jdbc.update("""
                insert into item_photo (id, business_id, item_name, content_type, data) values (?, ?, ?, ?, ?)
                on conflict (business_id, item_name)
                do update set id = excluded.id, content_type = excluded.content_type, data = excluded.data, created_at = now()
                """, UUID.randomUUID(), businessId, itemName == null ? "" : itemName, contentType, data);
    }

    public void removeUpload(UUID businessId, String itemName) {
        jdbc.update("delete from item_photo where business_id = ? and item_name = ?", businessId, itemName == null ? "" : itemName);
    }

    /** Keeps an owner's photo with its product when the product is renamed. */
    public void renameUpload(UUID businessId, String oldName, String newName) {
        if (oldName.equals(newName)) {
            return;
        }
        jdbc.update("delete from item_photo where business_id = ? and item_name = ?", businessId, newName);
        jdbc.update("update item_photo set item_name = ? where business_id = ? and item_name = ?", newName, businessId, oldName);
    }

    public Optional<Upload> upload(UUID id) {
        return jdbc.query("select content_type, data from item_photo where id = ?",
                rs -> rs.next() ? Optional.of(new Upload(rs.getString(1), rs.getBytes(2))) : Optional.empty(), id);
    }

    /**
     * The image type, read from the file's first bytes rather than trusting the browser, or
     * null if the file is not a JPEG, PNG or WebP picture.
     */
    public static String detectType(byte[] data) {
        if (data.length > 3 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8 && (data[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (data.length > 8 && (data[0] & 0xFF) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G') {
            return "image/png";
        }
        if (data.length > 12 && data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    /** Commons stores the author as HTML; keep only the readable text. */
    private static String plainText(String html) {
        String text = html.replaceAll("<[^>]+>", " ").replace("&amp;", "&").replace("&nbsp;", " ")
                .replaceAll("\\s+", " ").trim();
        return text.length() > 60 ? text.substring(0, 57) + "..." : text;
    }

    private static String normalise(String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        String q = query.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        return q.length() > 80 ? q.substring(0, 80) : q;
    }
}
