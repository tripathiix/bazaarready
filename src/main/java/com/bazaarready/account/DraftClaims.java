package com.bazaarready.account;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Keeps sites built before signing in from getting lost. Building is open to everyone, so a visitor's site
 * has no owner yet. We remember which build chats were started in this browser (in the server-side session,
 * the same trust as the private owner link that browser already holds), and the moment the person is signed
 * in, by any route, those sites become theirs and show in "My sites".
 */
@Component
public class DraftClaims {

    static final String KEY = "bazaarready.draftChats";
    private static final int MAX = 20;

    private final JdbcTemplate jdbc;
    private final AccountService accounts;

    DraftClaims(JdbcTemplate jdbc, AccountService accounts) {
        this.jdbc = jdbc;
        this.accounts = accounts;
    }

    /** Called when someone starts building. Signed-in builders don't need it: their site is theirs at once. */
    @SuppressWarnings("unchecked")
    public void remember(HttpSession session, UUID chatId) {
        if (chatId == null || accounts.currentId().isPresent()) {
            return;
        }
        Set<UUID> chats = session.getAttribute(KEY) instanceof Set<?> s ? new LinkedHashSet<>((Set<UUID>) s) : new LinkedHashSet<>();
        if (chats.size() < MAX) {
            chats.add(chatId);
        }
        session.setAttribute(KEY, chats);
    }

    /** Gives this browser's unclaimed sites to the signed-in account. Chats still building are kept for next time. */
    @SuppressWarnings("unchecked")
    public void claim(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null || !(session.getAttribute(KEY) instanceof Set<?> stored) || stored.isEmpty()) {
            return;
        }
        Optional<UUID> me = accounts.currentId();
        if (me.isEmpty()) {
            return;
        }
        Set<UUID> waiting = new LinkedHashSet<>();
        for (UUID chat : (Set<UUID>) stored) {
            List<UUID> business = jdbc.query("select business_id from agent_session where id = ?",
                    (rs, n) -> rs.getObject(1, UUID.class), chat);
            if (business.isEmpty()) {
                continue; // no such chat
            }
            if (business.get(0) == null) {
                waiting.add(chat); // the site isn't made yet
                continue;
            }
            jdbc.update("update business set account_id = ? where id = ? and account_id is null", me.get(), business.get(0));
        }
        if (waiting.isEmpty()) {
            session.removeAttribute(KEY);
        } else {
            session.setAttribute(KEY, waiting);
        }
    }
}
