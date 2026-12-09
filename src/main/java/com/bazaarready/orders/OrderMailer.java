package com.bazaarready.orders;

import com.bazaarready.profile.ProfileDtos.ProfileResponse;
import com.bazaarready.profile.ProfileService;
import jakarta.annotation.PreDestroy;
import jakarta.mail.internet.InternetAddress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Emails a customer their order or booking confirmation, and later "payment received", when they gave an
 * email address. Sent in the background from the BazaarReady mailbox, so a mail problem never slows down or
 * breaks an order. Only fixed text and the shop's own catalogue go into the email; nothing the customer typed
 * (name, address, note) is copied in, so the checkout can't be used to send someone else a message.
 */
@Service
public class OrderMailer {

    private static final Logger log = LoggerFactory.getLogger(OrderMailer.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.ENGLISH);

    private final ProfileService profiles;
    private final JavaMailSenderImpl mail;
    private final String from;
    private final String base;
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "order-mail");
        t.setDaemon(true);
        return t;
    });

    OrderMailer(ProfileService profiles,
                @Value("${bazaarready.smtp.host}") String host,
                @Value("${bazaarready.smtp.port}") int port,
                @Value("${bazaarready.smtp.username}") String username,
                @Value("${bazaarready.smtp.password}") String password,
                @Value("${bazaarready.smtp.starttls:true}") boolean starttls,
                @Value("${app.public-url:https://bazaarready.com}") String base) {
        this.profiles = profiles;
        this.from = username.trim();
        this.base = base.replaceAll("/+$", "");
        if (password.isBlank()) {
            this.mail = null;
            log.info("SMTP_PASSWORD is not set: order confirmation emails are off");
            return;
        }
        this.mail = new JavaMailSenderImpl();
        mail.setHost(host.trim());
        mail.setPort(port);
        mail.setUsername(from);
        mail.setPassword(password.trim());
        mail.setDefaultEncoding("UTF-8");
        Properties p = mail.getJavaMailProperties();
        p.put("mail.smtp.auth", "true");
        if (port == 465) {
            p.put("mail.smtp.ssl.enable", "true");
        } else if (starttls) {
            p.put("mail.smtp.starttls.enable", "true");
            p.put("mail.smtp.starttls.required", "true");
        }
        p.put("mail.smtp.connectiontimeout", "10000");
        p.put("mail.smtp.timeout", "15000");
        p.put("mail.smtp.writetimeout", "15000");
    }

    /** Whether an address looks like an email we can send to. */
    public static boolean looksLikeEmail(String email) {
        return email != null && email.length() <= 120 && email.matches("[^@\\s<>\"]+@[^@\\s<>\"]+\\.[a-zA-Z]{2,}");
    }

    void placed(ShopOrder order, List<OrderService.OrderLine> lines) {
        queue(order, () -> {
            ProfileResponse shop = profiles.get(order.getBusinessId());
            boolean booking = order.getKind() == ShopOrder.Kind.BOOKING;
            String subject = (booking ? "Booking request " : "Order ") + order.getNumber() + (booking ? " · " : " received · ") + shop.name();
            StringBuilder b = new StringBuilder();
            b.append(booking ? "Thank you! " + shop.name() + " has your booking request.\n\n"
                    : "Thank you! " + shop.name() + " has received your order.\n\n");
            b.append(booking ? "Booking number: " : "Order number: ").append(order.getNumber()).append("\n\n");
            for (OrderService.OrderLine line : lines) {
                b.append("  ").append(line.name());
                if (!booking) {
                    b.append(" × ").append(line.quantity());
                }
                if (line.unitPricePaise() > 0) {
                    b.append("   ").append(money(shop, line.lineTotalPaise()));
                }
                b.append("\n");
            }
            if (!booking) {
                if (order.getDeliveryPaise() > 0) {
                    b.append("  Delivery   ").append(money(shop, order.getDeliveryPaise())).append("\n");
                }
                b.append("\nTotal: ").append(money(shop, order.getTotalPaise())).append("\n");
            }
            if (order.getBookingDate() != null) {
                b.append(booking ? "\nDate: " : "\nDelivery date you asked for: ").append(DAY.format(order.getBookingDate()));
                if (booking && order.getBookingTime() != null && !order.getBookingTime().isBlank()) {
                    b.append(", ").append(order.getBookingTime());
                }
                b.append("\n");
            }
            b.append(booking ? "\nThe shop will confirm the time with you.\n" : "\nThe shop will confirm payment and delivery with you.\n");
            return new String[] { subject, finish(shop, order, b) };
        });
    }

    void paid(ShopOrder order) {
        queue(order, () -> {
            ProfileResponse shop = profiles.get(order.getBusinessId());
            String subject = "Payment received for order " + order.getNumber() + " · " + shop.name();
            StringBuilder b = new StringBuilder();
            b.append(shop.name()).append(" has received your payment of ").append(money(shop, order.getTotalPaise()))
                    .append(" for order ").append(order.getNumber()).append(". Thank you!\n");
            return new String[] { subject, finish(shop, order, b) };
        });
    }

    private String finish(ProfileResponse shop, ShopOrder order, StringBuilder b) {
        b.append("\nSee your order: ").append(base).append("/s/").append(shop.slug()).append("/order/").append(order.getId()).append("\n");
        String wa = shop.whatsappNumber() == null ? "" : shop.whatsappNumber().replaceAll("[^0-9]", "");
        if (wa.length() == 10) {
            wa = "91" + wa;
        }
        if (wa.length() >= 8) {
            b.append("Questions? WhatsApp the shop: https://wa.me/").append(wa).append("\n");
        }
        b.append("\n--\nSent by BazaarReady for ").append(shop.name())
                .append(", because this email address was given with the order. Please don't reply to this email.\n");
        return b.toString();
    }

    private void queue(ShopOrder order, java.util.function.Supplier<String[]> build) {
        String to = order.getCustomerEmail();
        if (mail == null || !looksLikeEmail(to)) {
            return;
        }
        sender.execute(() -> {
            for (int attempt = 1; attempt <= 2; attempt++) {
                try {
                    String[] email = build.get();
                    var message = mail.createMimeMessage();
                    var helper = new MimeMessageHelper(message, false, StandardCharsets.UTF_8.name());
                    String name = email[0].substring(email[0].lastIndexOf(" · ") + 3) + " via BazaarReady";
                    helper.setFrom(new InternetAddress(from, name, StandardCharsets.UTF_8.name()));
                    helper.setTo(to);
                    helper.setSubject(email[0]);
                    helper.setText(email[1]);
                    mail.send(message);
                    log.info("Order email for {} sent", order.getNumber());
                    return;
                } catch (Exception e) {
                    log.warn("Order email for {} not sent (try {}): {}", order.getNumber(), attempt, e.getMessage());
                }
            }
        });
    }

    private static String money(ProfileResponse shop, long paise) {
        String c = shop.currency() == null ? "" : shop.currency().trim();
        boolean rupees = c.isEmpty() || c.equals("₹") || c.equalsIgnoreCase("INR") || c.equalsIgnoreCase("Rs");
        NumberFormat f = NumberFormat.getNumberInstance(rupees ? Locale.forLanguageTag("en-IN") : Locale.ENGLISH);
        f.setMaximumFractionDigits(paise % 100 == 0 ? 0 : 2);
        f.setMinimumFractionDigits(paise % 100 == 0 ? 0 : 2);
        return (rupees ? "₹" : c + " ") + f.format(paise / 100.0);
    }

    @PreDestroy
    void stop() {
        sender.shutdown();
    }
}
