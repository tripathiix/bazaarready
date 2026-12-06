package com.bazaarready.extras;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Tells an owner it may be time for their own domain, once the shop is doing well. Sites start free on
 * bazaarready.com, so a domain is suggested only after real orders or chats, never as a cost before the first
 * sale. Uses only numbers BazaarReady already keeps (orders, bookings, chats, the publish date): no visitor
 * tracking. The owner can hide it for 30 days or for good; that choice is kept in their browser.
 */
@Component
public class DomainNudge {

    /** What the banner says. {@code domain} and {@code price} may be null when there is no good suggestion. */
    public record Nudge(String headline, String domain, String price) {
    }

    static final int ORDERS = 5;
    static final int CHATS = 10;
    static final int DAYS_WITH_AN_ORDER = 30;

    private final JdbcTemplate jdbc;

    DomainNudge(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Nudge> check(UUID businessId, String shopName, String currency) {
        Map<String, Object> row = jdbc.queryForMap("""
                select b.status, b.sample, b.published_at,
                       (select count(*) from shop_order o where o.business_id = b.id)::int as orders,
                       (select count(*) from chat_thread t where t.business_id = b.id)::int as chats
                from business b where b.id = ?
                """, businessId);
        if (!"PUBLISHED".equals(row.get("status")) || Boolean.TRUE.equals(row.get("sample"))) {
            return Optional.empty();
        }
        int orders = ((Number) row.get("orders")).intValue();
        int chats = ((Number) row.get("chats")).intValue();
        long days = 0;
        Object published = row.get("published_at");
        if (published instanceof java.sql.Timestamp t) {
            days = Duration.between(t.toInstant(), OffsetDateTime.now().toInstant()).toDays();
        } else if (published instanceof OffsetDateTime t) {
            days = Duration.between(t, OffsetDateTime.now()).toDays();
        }
        String headline;
        if (orders >= ORDERS) {
            headline = shopName + " has had " + orders + " orders and bookings so far.";
        } else if (chats >= CHATS) {
            headline = chats + " customers have chatted with " + shopName + ".";
        } else if (days >= DAYS_WITH_AN_ORDER && orders >= 1) {
            headline = shopName + " has been live for " + days + " days and is getting orders.";
        } else {
            return Optional.empty();
        }
        boolean rupees = "INR".equals(DomainPrices.codeFor(currency));
        String name = shopName == null ? "" : shopName.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
        String domain = name.length() >= 3 && name.length() <= 40 ? name + (rupees ? ".in" : ".com") : null;
        // India: GoDaddy's .in first-year price (see DomainPrices); elsewhere the dashboard's cost table has the details.
        Object local = ((Map<?, ?>) DomainPrices.table().get("india")).get("localFirst");
        String price = rupees ? "about ₹" + local + " for the first year, plus GST" : null;
        return Optional.of(new Nudge(headline, domain, price));
    }
}
