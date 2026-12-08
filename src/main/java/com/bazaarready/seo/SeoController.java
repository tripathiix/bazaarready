package com.bazaarready.seo;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * robots.txt and sitemap.xml, so search engines can find every published shop and its pages. Sample shops are
 * left out of the sitemap (they are not real businesses) and say "noindex" on their own pages; owner pages,
 * checkout and the API are closed to crawlers.
 */
@RestController
class SeoController {

    private final JdbcTemplate jdbc;
    private final SeoSupport seo;

    SeoController(JdbcTemplate jdbc, SeoSupport seo) {
        this.jdbc = jdbc;
        this.seo = seo;
    }

    @GetMapping(value = "/robots.txt", produces = MediaType.TEXT_PLAIN_VALUE)
    String robots() {
        return """
                User-agent: *
                Allow: /
                Disallow: /owner/
                Disallow: /api/
                Disallow: /account
                Disallow: /login
                Disallow: /*/checkout
                Disallow: /*/cart
                Disallow: /*/order/

                Sitemap: %s/sitemap.xml
                """.formatted(seo.base());
    }

    @GetMapping(value = "/sitemap.xml", produces = MediaType.APPLICATION_XML_VALUE)
    ResponseEntity<String> sitemap() {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<urlset xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\">\n");
        for (String path : List.of("/", "/features", "/templates", "/guide", "/usage", "/contact", "/privacy")) {
            url(xml, path, null);
        }
        List<Map<String, Object>> shops = jdbc.queryForList("""
                select b.id, b.slug, b.published_at from business b
                where b.status = 'PUBLISHED' and not coalesce(b.sample, false)
                order by b.published_at desc nulls last limit 5000
                """);
        for (Map<String, Object> shop : shops) {
            String base = "/s/" + shop.get("slug");
            Object published = shop.get("published_at");
            String day = published == null ? null : published.toString().substring(0, 10);
            url(xml, base, day);
            url(xml, base + "/about", day);
            for (Object id : jdbc.queryForList("select id from product where business_id = ? limit 500", Object.class, shop.get("id"))) {
                url(xml, base + "/item/" + id, day);
            }
        }
        xml.append("</urlset>\n");
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_XML).body(xml.toString());
    }

    private void url(StringBuilder xml, String path, String lastmod) {
        xml.append("  <url><loc>").append(seo.base()).append(path.replace("&", "&amp;")).append("</loc>");
        if (lastmod != null) {
            xml.append("<lastmod>").append(lastmod).append("</lastmod>");
        }
        xml.append("</url>\n");
    }
}
