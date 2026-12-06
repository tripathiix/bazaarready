package com.bazaarready.account;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Sign-in, sign-up and the "My sites" page. */
@Controller
class AuthController {

    private final AccountService accounts;
    private final SecurityContextRepository contexts;
    private final JdbcTemplate jdbc;
    private final DraftClaims drafts;

    @org.springframework.beans.factory.annotation.Value("${bazaarready.google.client-id:}")
    private String googleId;

    @org.springframework.web.bind.annotation.ModelAttribute("googleEnabled")
    boolean googleEnabled() {
        return googleId != null && !googleId.isBlank();
    }

    AuthController(AccountService accounts, SecurityContextRepository contexts, JdbcTemplate jdbc, DraftClaims drafts) {
        this.drafts = drafts;
        this.accounts = accounts;
        this.contexts = contexts;
        this.jdbc = jdbc;
    }

    @GetMapping("/login")
    String login() {
        return accounts.me().signedIn() ? "redirect:/" : "auth/login";
    }

    /**
     * The Publish button for someone not signed in comes here: Spring sends them to sign in (or sign up) first,
     * then back here, and this returns them to their chat, which finishes the publish. The "Test my site"
     * button does the same with then=test, and the chat starts the test.
     */
    @GetMapping("/publish-signin")
    String publishSignin(@RequestParam java.util.UUID session, @RequestParam(defaultValue = "publish") String then,
                         HttpServletRequest request) {
        drafts.claim(request);
        if ("test".equals(then)) {
            // Straight to the site's own dashboard, which starts the test: a page that can't get lost.
            List<UUID> key = jdbc.query("""
                    select b.owner_key from agent_session s join business b on b.id = s.business_id where s.id = ?
                    """, (rs, n) -> rs.getObject(1, UUID.class), session);
            if (!key.isEmpty() && key.get(0) != null) {
                return "redirect:/owner/" + key.get(0) + "?test=1#tests";
            }
        }
        // Publishing finishes in the chat, which then opens the site's dashboard.
        return "redirect:/?session=" + session + "&publish=1";
    }

    /** Addresses people often guess for signing in and the dashboard. */
    @GetMapping({"/signin", "/sign-in"})
    String signinAlias() {
        return "redirect:/login";
    }

    @GetMapping({"/dashboard", "/my-sites"})
    String dashboardAlias() {
        return "redirect:/account";
    }

    @GetMapping("/signup")
    String signupPage() {
        return accounts.me().signedIn() ? "redirect:/" : "auth/signup";
    }

    @PostMapping("/signup")
    String signup(@RequestParam(defaultValue = "") String name, @RequestParam(defaultValue = "") String email,
                  @RequestParam(defaultValue = "") String password, @RequestParam(defaultValue = "") String confirm,
                  HttpServletRequest request, HttpServletResponse response, Model model) {
        try {
            accounts.signUp(name, email, password, confirm);
        } catch (AccountService.SignUpException e) {
            model.addAttribute("error", e.getMessage());
            model.addAttribute("name", name);
            model.addAttribute("email", email);
            return "auth/signup";
        }
        // Sign the new owner in straight away, on a fresh session id.
        UserDetails user = accounts.loadUserByUsername(email);
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities()));
        SecurityContextHolder.setContext(context);
        if (request.getSession(false) != null) {
            request.changeSessionId();
        }
        contexts.saveContext(context, request, response);
        // Back to where they were going (usually their dashboard), but only ever to a page on this site.
        var cache = new org.springframework.security.web.savedrequest.HttpSessionRequestCache();
        var saved = cache.getRequest(request, response);
        if (saved != null) {
            cache.removeRequest(request, response);
            java.net.URI target = java.net.URI.create(saved.getRedirectUrl());
            String path = target.getRawPath() + (target.getRawQuery() == null ? "" : "?" + target.getRawQuery());
            if (path.startsWith("/") && !path.startsWith("//")) {
                return "redirect:" + path;
            }
        }
        drafts.claim(request);
        Integer owned = jdbc.queryForObject("select count(*) from business where account_id = ?", Integer.class,
                accounts.requireCurrentId());
        return owned != null && owned > 0 ? "redirect:/account" : "redirect:/?welcome";
    }

    /** "My sites": every site this account owns, with its public link and private dashboard. */
    @GetMapping("/account")
    String account(Model model, HttpServletRequest request) {
        UUID me = accounts.requireCurrentId();
        drafts.claim(request); // sites this browser built before signing in
        List<Map<String, Object>> sites = jdbc.queryForList("""
                select name, slug, status, owner_key, published_at, created_at
                from business where account_id = ? order by created_at desc
                """, me);
        model.addAttribute("me", accounts.me());
        model.addAttribute("sites", sites);
        return "auth/account";
    }

    @GetMapping("/api/me")
    @ResponseBody
    AccountService.Me me(HttpServletRequest request) {
        drafts.claim(request); // every page asks this once signed in, so drafts are claimed whichever way they signed in
        return accounts.me();
    }
}
