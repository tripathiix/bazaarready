package com.bazaarready.testing;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The technical half of "Test my site": no AI, just measurements. It walks every page of the shop the way a
 * visitor's phone would download them and checks that pages open, links work, pages are light and quick on
 * mobile data, the page is set up for phone screens, and photos and form fields are described. It reads the
 * pages' code; it does not draw them, so it cannot see how a layout looks.
 */
@Component
class TechCheck {

    enum Level { PASS, WARN, FAIL }

    record Item(String name, Level level, String detail) {
    }

    record Report(int pages, int passed, int total, List<Item> items) {
    }

    static final int MAX_PAGES = 30;
    static final int MAX_IMAGES = 60;
    static final long SLOW_MS = 1500;
    static final long HEAVY_PAGE = 1_500_000;
    static final long HEAVY_IMAGE = 400_000;

    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final String origin;

    TechCheck(@Value("${server.port:8080}") int port) {
        this.origin = "http://127.0.0.1:" + port;
    }

    private record Fetched(int status, long millis, byte[] body) {
    }

    private Fetched fetch(String path) {
        long start = System.nanoTime();
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(origin + path))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "BazaarReady-TechCheck (Android; mobile)")
                    .GET().build();
            HttpResponse<byte[]> res = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            return new Fetched(res.statusCode(), (System.nanoTime() - start) / 1_000_000, res.body());
        } catch (Exception e) {
            return new Fetched(0, (System.nanoTime() - start) / 1_000_000, new byte[0]);
        }
    }

    /** A link or image address as a path on this server, or null if it points to another website. */
    static String localPath(String raw) {
        if (raw == null || raw.isBlank() || raw.startsWith("#") || raw.startsWith("mailto:") || raw.startsWith("tel:")
                || raw.startsWith("javascript:") || raw.startsWith("data:")) {
            return null;
        }
        try {
            URI uri = URI.create(raw.strip().replace(" ", "%20"));
            if (uri.getHost() != null) {
                String host = uri.getHost();
                if (!host.equals("bazaarready.com") && !host.equals("www.bazaarready.com")
                        && !host.equals("localhost") && !host.equals("127.0.0.1")) {
                    return null;
                }
            } else if (!raw.startsWith("/")) {
                return null;
            }
            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) {
                return null;
            }
            return path + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    Report run(String slug) {
        String base = "/s/" + slug;
        Deque<String> queue = new ArrayDeque<>(List.of(base));
        Set<String> seen = new LinkedHashSet<>(queue);
        Map<String, Integer> broken = new LinkedHashMap<>();
        Map<String, Long> slow = new LinkedHashMap<>();
        Map<String, Long> pageBytes = new LinkedHashMap<>();
        Map<String, Set<String>> pageImages = new LinkedHashMap<>();
        List<String> noViewport = new ArrayList<>();
        List<String> noTitle = new ArrayList<>();
        int imagesWithoutAlt = 0;
        int fieldsWithoutLabel = 0;
        boolean adapts = false;
        boolean homeDescribed = false, homePreview = false, homeData = false;
        long slowest = 0;
        String slowestPage = base;
        int pages = 0;

        while (!queue.isEmpty() && pages < MAX_PAGES) {
            String path = queue.poll();
            Fetched f = fetch(path);
            pages++;
            if (f.status() == 0 || f.status() >= 400) {
                broken.put(path, f.status());
                continue;
            }
            if (f.millis() > slowest) {
                slowest = f.millis();
                slowestPage = path;
            }
            if (f.millis() > SLOW_MS) {
                slow.put(path, f.millis());
            }
            pageBytes.put(path, (long) f.body().length);
            Document doc = Jsoup.parse(new String(f.body(), StandardCharsets.UTF_8), origin + path);
            if (doc.selectFirst("meta[name=viewport][content*=width=device-width]") == null) {
                noViewport.add(path);
            }
            if (path.equals(base)) {
                homeDescribed = doc.selectFirst("meta[name=description]") != null;
                homePreview = doc.selectFirst("meta[property=og:image]") != null && doc.selectFirst("meta[property=og:title]") != null;
                homeData = doc.selectFirst("script[type=application/ld+json]") != null;
            }
            if (doc.title().isBlank()) {
                noTitle.add(path);
            }
            if (!adapts) {
                for (Element style : doc.select("style")) {
                    if (style.data().contains("@media")) {
                        adapts = true;
                        break;
                    }
                }
            }
            Set<String> imgs = new LinkedHashSet<>();
            for (Element img : doc.select("img")) {
                if (!img.hasAttr("alt")) {
                    imagesWithoutAlt++;
                }
                String p = localPath(img.attr("src"));
                if (p != null) {
                    imgs.add(p);
                }
            }
            pageImages.put(path, imgs);
            for (Element input : doc.select("input:not([type=hidden]):not([type=submit]):not([type=button]), select, textarea")) {
                String id = input.id();
                boolean labelled = input.closest("label") != null
                        || (!id.isEmpty() && doc.selectFirst("label[for=" + id + "]") != null)
                        || !input.attr("aria-label").isBlank() || !input.attr("aria-labelledby").isBlank()
                        || !input.attr("title").isBlank();
                if (!labelled) {
                    fieldsWithoutLabel++;
                }
            }
            for (Element a : doc.select("a[href]")) {
                String p = localPath(a.attr("href"));
                if (p == null) {
                    continue;
                }
                int hash = p.indexOf('#');
                if (hash >= 0) {
                    p = p.substring(0, hash);
                }
                if ((p.equals(base) || p.startsWith(base + "/")) && !p.contains("/checkout") && !p.contains("/order/")
                        && seen.add(p)) {
                    queue.add(p);
                }
            }
        }

        // Photos: download each once and add its size to every page that shows it.
        Map<String, Long> imageBytes = new LinkedHashMap<>();
        List<String> heavyImages = new ArrayList<>();
        for (Set<String> imgs : pageImages.values()) {
            for (String img : imgs) {
                if (imageBytes.containsKey(img) || imageBytes.size() >= MAX_IMAGES) {
                    continue;
                }
                Fetched f = fetch(img);
                long size = f.status() >= 200 && f.status() < 300 ? f.body().length : 0;
                imageBytes.put(img, size);
                if (f.status() == 0 || f.status() >= 400) {
                    broken.put(img, f.status());
                } else if (size > HEAVY_IMAGE) {
                    heavyImages.add(img);
                }
            }
        }
        long heaviest = 0;
        String heaviestPage = base;
        for (Map.Entry<String, Long> e : pageBytes.entrySet()) {
            long total = e.getValue();
            for (String img : pageImages.getOrDefault(e.getKey(), Set.of())) {
                total += imageBytes.getOrDefault(img, 0L);
            }
            if (total > heaviest) {
                heaviest = total;
                heaviestPage = e.getKey();
            }
        }

        List<Item> items = new ArrayList<>();
        items.add(broken.isEmpty()
                ? new Item("Every page and photo opens", Level.PASS, pages + " pages and " + imageBytes.size() + " photos checked, none broken.")
                : new Item("Broken pages or photos", Level.FAIL, broken.size() + " did not open: " + shortList(broken.keySet())));
        items.add(slow.isEmpty()
                ? new Item("Pages answer quickly", Level.PASS, "Slowest page: " + slowest + " ms (" + nice(slowestPage, base) + ").")
                : new Item("Some pages are slow", Level.WARN, slow.size() + " took over " + SLOW_MS / 1000.0 + " s, slowest " + slowest + " ms ("
                        + nice(slowestPage, base) + ")."));
        items.add(heaviest <= HEAVY_PAGE
                ? new Item("Light on mobile data", Level.PASS, "Heaviest page with its photos: " + kb(heaviest) + " (" + nice(heaviestPage, base) + ").")
                : new Item("A page is heavy on mobile data", Level.WARN, nice(heaviestPage, base) + " downloads " + kb(heaviest)
                        + " with its photos. On slow data that can take a long time."));
        items.add(heavyImages.isEmpty()
                ? new Item("Photos are a sensible size", Level.PASS, "No photo is over " + kb(HEAVY_IMAGE) + ".")
                : new Item("Some photos are large", Level.WARN, heavyImages.size() + " photos are over " + kb(HEAVY_IMAGE) + "."));
        items.add(noViewport.isEmpty() && adapts
                ? new Item("Set up for phone screens", Level.PASS, "Every page fits the phone's width, and the layout changes for small screens.")
                : new Item("Not set up for phone screens", Level.FAIL, noViewport.isEmpty()
                        ? "The layout does not change for small screens."
                        : noViewport.size() + " pages do not fit the phone's width: " + shortList(noViewport)));
        items.add(imagesWithoutAlt == 0
                ? new Item("Photos are described", Level.PASS, "Every photo has a description for screen readers, or is marked as decoration.")
                : new Item("Photos without a description", Level.WARN, imagesWithoutAlt + " photos have no description for people using screen readers."));
        items.add(fieldsWithoutLabel == 0
                ? new Item("Form fields have labels", Level.PASS, "Every box a customer fills in says what it is for.")
                : new Item("Form fields without labels", Level.WARN, fieldsWithoutLabel + " boxes have no label, which confuses screen readers."));
        items.add(noTitle.isEmpty()
                ? new Item("Every page has a title", Level.PASS, "Shown in the browser tab and in search results.")
                : new Item("Pages without a title", Level.WARN, shortList(noTitle)));
        items.add(homeDescribed && homePreview && homeData
                ? new Item("Ready for Google and shared links", Level.PASS, "A search description, a preview photo for WhatsApp and Instagram links, and business details Google can read.")
                : new Item("Not ready for Google or shared links", Level.WARN, (!homeDescribed ? "No search description. " : "")
                        + (!homePreview ? "No preview photo for shared links. " : "") + (!homeData ? "No business details for Google." : "")));
        int passed = (int) items.stream().filter(i -> i.level() == Level.PASS).count();
        return new Report(pages, passed, items.size(), items);
    }

    private static String nice(String path, String base) {
        String p = path.substring(Math.min(path.length(), base.length()));
        return p.isEmpty() ? "home page" : p;
    }

    private static String kb(long bytes) {
        return bytes >= 1_000_000 ? String.format("%.1f MB", bytes / 1_000_000.0) : (bytes / 1000) + " KB";
    }

    private static String shortList(java.util.Collection<String> items) {
        List<String> list = new ArrayList<>(items);
        String head = String.join(", ", list.subList(0, Math.min(3, list.size())));
        return list.size() > 3 ? head + " and " + (list.size() - 3) + " more" : head;
    }
}
