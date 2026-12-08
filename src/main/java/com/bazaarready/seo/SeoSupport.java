package com.bazaarready.seo;

import com.bazaarready.profile.ProfileDtos.ProductResponse;
import com.bazaarready.profile.ProfileDtos.ProfileResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What search engines and link previews read on each shop page: the page's one true address (canonical),
 * the photo and words WhatsApp, Instagram and Facebook show when a link is shared, and structured data
 * (schema.org) so Google understands it is a business with products and prices. Used from site/parts.html
 * as {@code @seo}.
 */
@Component("seo")
@ControllerAdvice(basePackages = "com.bazaarready.site")
public class SeoSupport {

    private final String base;
    private final ObjectMapper json = new ObjectMapper();

    SeoSupport(@Value("${app.public-url:https://bazaarready.com}") String base) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    public String base() {
        return base;
    }

    /** The page's address without the query, for the canonical link and og:url. */
    @ModelAttribute("canonicalUrl")
    String canonical(HttpServletRequest request) {
        return base + request.getRequestURI();
    }

    /** A photo address made absolute, because link previews need full addresses. Falls back to the logo. */
    public String image(String url) {
        if (url == null || url.isBlank()) {
            return base + "/logo-mark.png";
        }
        return url.startsWith("/") ? base + url : url;
    }

    /** schema.org data for a shop's home page, as JSON safe to place inside a script tag. */
    public String shopData(ProfileResponse shop, String imageUrl) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("@context", "https://schema.org");
        m.put("@type", "SHOWCASE".equals(shop.style()) ? "Organization" : "LocalBusiness");
        m.put("name", shop.name());
        m.put("url", base + "/s/" + shop.slug());
        if (shop.tagline() != null) {
            m.put("description", shop.tagline());
        }
        m.put("image", image(imageUrl));
        if (shop.whatsappNumber() != null && !shop.whatsappNumber().isBlank()) {
            String digits = shop.whatsappNumber().replaceAll("[^0-9]", "");
            m.put("telephone", "+" + (digits.length() == 10 ? "91" + digits : digits));
        }
        if (shop.location() != null && !shop.location().isBlank() && !"SHOWCASE".equals(shop.style())) {
            m.put("address", Map.of("@type", "PostalAddress", "addressLocality", shop.location()));
        }
        if (shop.hours() != null && !shop.hours().isBlank() && !"SHOWCASE".equals(shop.style())) {
            m.put("openingHours", shop.hours());
        }
        List<Map<String, Object>> offers = shop.products().stream().filter(p -> p.priceRupees() != null).limit(30)
                .map(p -> offer(shop, p)).toList();
        if (!offers.isEmpty() && !"SHOWCASE".equals(shop.style())) {
            m.put("makesOffer", offers);
        }
        return write(m);
    }

    /** schema.org data for one product page. */
    public String productData(ProfileResponse shop, ProductResponse p, String imageUrl) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("@context", "https://schema.org");
        m.put("@type", "Product");
        m.put("name", p.name());
        if (p.description() != null) {
            m.put("description", p.description());
        }
        if (imageUrl != null) {
            m.put("image", image(imageUrl));
        }
        m.put("brand", Map.of("@type", "Brand", "name", shop.name()));
        if (p.priceRupees() != null) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("@type", "Offer");
            o.put("price", p.priceRupees().toPlainString());
            o.put("priceCurrency", com.bazaarready.extras.DomainPrices.codeFor(shop.currency()));
            o.put("url", base + "/s/" + shop.slug() + "/item/" + p.id());
            o.put("availability", "https://schema.org/InStock");
            m.put("offers", o);
        }
        return write(m);
    }

    private Map<String, Object> offer(ProfileResponse shop, ProductResponse p) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("@type", "Product");
        item.put("name", p.name());
        item.put("url", base + "/s/" + shop.slug() + "/item/" + p.id());
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("@type", "Offer");
        o.put("price", p.priceRupees().toPlainString());
        o.put("priceCurrency", com.bazaarready.extras.DomainPrices.codeFor(shop.currency()));
        o.put("itemOffered", item);
        return o;
    }

    private String write(Map<String, Object> m) {
        try {
            return json.writeValueAsString(m).replace("</", "<\\/");
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return "{}";
        }
    }
}
