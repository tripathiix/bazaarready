package com.bazaarready.extras;

import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Checks whether domain names are still free, live, by asking the official registry of each ending through
 * RDAP, the public lookup service every registry runs (Verisign for .com, NIXI for .in). GoDaddy's own
 * availability API is open only to accounts holding 50 or more domains, so BazaarReady asks the registries
 * directly and then hands the owner to GoDaddy's checkout with the name filled in. A free answer means "not
 * registered right now", so the page says "looks free" and GoDaddy confirms it at checkout.
 */
@Component
public class DomainCheck {

    public enum Status { FREE, TAKEN, UNKNOWN }

    public record Result(String domain, Status status, String godaddyUrl) {
    }

    /** Registry lookup servers, from IANA's RDAP list (data.iana.org/rdap/dns.json). */
    private static final Map<String, String> RDAP = Map.of(
            "com", "https://rdap.verisign.com/com/v1/domain/",
            "in", "https://rdap.nixiregistry.in/rdap/domain/");

    private static final Duration CACHE_FOR = Duration.ofMinutes(30);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final Map<String, Map.Entry<Instant, Status>> cache = new ConcurrentHashMap<>();

    /** The label part of a domain made from a shop name: lower-case letters and digits only. */
    public static String label(String name) {
        if (name == null) {
            return "";
        }
        String s = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD)
                .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return s.length() > 40 ? s.substring(0, 40) : s;
    }

    /** A few good names to try for a shop, most natural first. Indian shops get .in first. */
    public static List<String> suggestions(String shopName, boolean india) {
        String full = label(shopName);
        if (full.length() < 3) {
            return List.of();
        }
        // Long names make clumsy domains, so the first two words come first when the name is long.
        String[] words = shopName.strip().split("\s+");
        String shortName = words.length > 2 ? label(words[0] + words[1]) : full;
        String first = india ? ".in" : ".com";
        String second = india ? ".com" : ".in";
        Set<String> out = new LinkedHashSet<>();
        for (String base : shortName.length() >= 3 ? List.of(shortName, full) : List.of(full)) {
            out.add(base + first);
            out.add(base + second);
        }
        if (india) {
            out.add(shortName.length() >= 3 ? shortName + ".co.in" : full + ".co.in");
        }
        return new ArrayList<>(out).subList(0, Math.min(5, out.size()));
    }

    /** Checks several names at once; each lookup gives up after a few seconds and reports UNKNOWN. */
    public List<Result> check(List<String> domains) {
        List<CompletableFuture<Result>> jobs = domains.stream().limit(6)
                .map(d -> CompletableFuture.supplyAsync(() -> new Result(d, status(d), godaddyUrl(d))))
                .toList();
        return jobs.stream().map(CompletableFuture::join).toList();
    }

    public static String godaddyUrl(String domain) {
        return "https://www.godaddy.com/domainsearch/find?domainToCheck=" + URLEncoder.encode(domain, StandardCharsets.UTF_8);
    }

    /** Whether a typed name is a domain we can look up: letters, digits and hyphens, ending in .com, .in or .co.in. */
    public static boolean checkable(String domain) {
        return domain != null && domain.matches("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.(com|in|co\\.in)");
    }

    Status status(String domain) {
        if (!checkable(domain)) {
            return Status.UNKNOWN;
        }
        Map.Entry<Instant, Status> hit = cache.get(domain);
        if (hit != null && hit.getKey().isAfter(Instant.now())) {
            return hit.getValue();
        }
        String tld = domain.endsWith(".com") ? "com" : "in";
        Status s;
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(RDAP.get(tld) + domain))
                    .timeout(Duration.ofSeconds(5))
                    .header("Accept", "application/rdap+json")
                    .GET().build();
            int code = http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
            s = code == 404 ? Status.FREE : code == 200 ? Status.TAKEN : Status.UNKNOWN;
        } catch (Exception e) {
            s = Status.UNKNOWN;
        }
        if (s != Status.UNKNOWN) {
            cache.put(domain, Map.entry(Instant.now().plus(CACHE_FOR), s));
        }
        return s;
    }
}
