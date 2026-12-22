package com.example.delivery_backend.me;

import com.example.delivery_backend.agent.AgentRepository;
import com.example.delivery_backend.college.CampusService;
import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.common.Json;
import com.example.delivery_backend.delivery.RequestRepository;
import com.example.delivery_backend.delivery.RequestRow;
import com.example.delivery_backend.notification.Notifier;
import com.example.delivery_backend.security.AuthPrincipal;
import com.example.delivery_backend.security.VerifiedToken;
import org.slf4j.Logger;
import org.springframework.dao.DuplicateKeyException;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** /v1/me: bootstrap, phone sync, profile, deletion, devices, Live Activity tokens (PLANS/03 §4.3–4.4). */
@Service
public class MeService {

    private static final Logger log = LoggerFactory.getLogger(MeService.class);

    private final JdbcClient jdbc;
    private final UserRepository users;
    private final AgentRepository agents;
    private final CampusService campus;
    private final Clock clock;

    private final RequestRepository requests;
    private final Notifier notifier;

    public MeService(JdbcClient jdbc, UserRepository users, AgentRepository agents, CampusService campus, Clock clock,
                     RequestRepository requests, Notifier notifier) {
        this.jdbc = jdbc;
        this.users = users;
        this.agents = agents;
        this.campus = campus;
        this.clock = clock;
        this.requests = requests;
        this.notifier = notifier;
    }

    /** Idempotent upsert of the user from the verified token; returns the onboarding gates. */
    @Transactional
    public Map<String, Object> bootstrap(AuthPrincipal principal) {
        VerifiedToken t = principal.token();
        String email = t.email().trim().toLowerCase(Locale.ROOT);
        UserRow user = users.byFirebaseUid(t.uid()).orElse(null);
        if (user == null) {
            UserRow byEmail = users.byEmail(email).orElse(null);
            if (byEmail != null) {
                if ("BANNED".equals(byEmail.status()) || "DELETED".equals(byEmail.status())) {
                    throw ApiException.forbidden("USER_BANNED", "This account can't use the app");
                }
                // The Firebase user was deleted and recreated: re-attach the existing row (PLANS/03 §4.3).
                jdbc.sql("UPDATE app_user SET firebase_uid = :uid, updated_at = now() WHERE id = :id")
                        .param("uid", t.uid()).param("id", byEmail.id()).update();
                audit(byEmail.id(), "USER_REATTACHED", byEmail.id(), Map.of("oldUid", byEmail.firebaseUid()),
                        Map.of("newUid", t.uid()));
                log.info("Re-attached user {} to a new Firebase uid", byEmail.id());
            } else {
                jdbc.sql("""
                        INSERT INTO app_user (id, college_id, firebase_uid, email, display_name, photo_url)
                        VALUES (:id, :c, :uid, :email, :name, :photo) ON CONFLICT (firebase_uid) DO NOTHING""")
                        .param("id", Ids.newId()).param("c", principal.collegeId()).param("uid", t.uid())
                        .param("email", email).param("name", t.name()).param("photo", t.picture())
                        .update();
            }
        } else {
            // Keep the Google photo fresh; never overwrite a name the user edited.
            jdbc.sql("UPDATE app_user SET photo_url = coalesce(:photo, photo_url), "
                            + "display_name = coalesce(display_name, :name), updated_at = now() WHERE id = :id")
                    .param("photo", t.picture()).param("name", t.name()).param("id", user.id()).update();
        }
        UserRow fresh = users.byFirebaseUid(t.uid()).orElseThrow();
        return gates(fresh, t);
    }

    public Map<String, Object> gates(UserRow user, VerifiedToken token) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("user", profile(user));
        v.put("profileComplete", user.displayName() != null && !user.displayName().isBlank()
                && user.defaultDropLocationId() != null);
        v.put("admin", token.admin());
        v.put("agentStatus", agents.find(user.id()).map(a -> a.kycStatus()).orElse("NOT_STARTED"));
        return v;
    }

    public Map<String, Object> profile(UserRow u) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", u.id());
        v.put("email", u.email());
        v.put("phone", u.phoneE164());
        v.put("displayName", u.displayName());
        v.put("photoUrl", u.photoUrl());
        v.put("defaultDropLocationId", u.defaultDropLocationId());
        v.put("ratingAvg", u.ratingAvg());
        v.put("ratingCount", u.ratingCount());
        v.put("status", u.status());
        v.put("gender", u.gender());
        return v;
    }

    @Transactional
    public Map<String, Object> updateProfile(AuthPrincipal principal, String displayName, UUID defaultDropLocationId, String phone, String gender) {
        UserRow user = principal.requireUser();
        if (displayName != null && (displayName.isBlank() || displayName.length() > 60)) {
            throw ApiException.validation("displayName must be 1 to 60 characters");
        }
        if (defaultDropLocationId != null) {
            campus.requireUsable(user.collegeId(), defaultDropLocationId, false);
        }
        // Gender decides which hostels an agent may deliver to, so it can't be switched once given.
        if (gender != null && ("FEMALE".equals(user.gender()) || "MALE".equals(user.gender()))
                && !gender.equals(user.gender())) {
            throw ApiException.conflict("GENDER_LOCKED", "Gender can't be changed once it is set");
        }
        String e164 = null;
        if (phone != null) {
            String digits = phone.trim();
            e164 = digits.startsWith("+91") ? digits : "+91" + digits;
            if (!e164.matches("\\+91[6-9]\\d{9}")) {
                throw ApiException.validation("phone must be a 10-digit Indian mobile number");
            }
        }
        try {
            // Phone is user-entered, not OTP-verified, so phone_verified stays false.
            jdbc.sql("""
                    UPDATE app_user SET display_name = coalesce(:n, display_name),
                           default_drop_location_id = coalesce(:d, default_drop_location_id),
                           phone_changed_at = CASE WHEN :p::text IS NOT NULL AND phone_e164 IS DISTINCT FROM :p::text
                                                   THEN now() ELSE phone_changed_at END,
                           phone_e164 = coalesce(:p::text, phone_e164), gender = coalesce(:g::text, gender),
                           updated_at = now() WHERE id = :id""")
                    .param("n", displayName == null ? null : displayName.trim()).param("d", defaultDropLocationId)
                    .param("p", e164).param("g", gender).param("id", user.id()).update();
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("PHONE_IN_USE", "This number is linked to another account");
        }
        return gates(users.byId(user.id()).orElseThrow(), principal.token());
    }

    /**
     * Account deletion (PLANS/09 §3): blocked while an order is active or disputed. PII is removed; financial
     * rows are kept for accounting. The Firebase uid is released so the person could sign up fresh later.
     */
    @Transactional
    public void delete(AuthPrincipal principal) {
        UserRow user = principal.requireUser();
        int active = jdbc.sql("""
                SELECT count(*) FROM delivery_request WHERE (requester_id = :u OR agent_id = :u)
                  AND status IN ('PAYMENT_PENDING','OPEN','ACCEPTED','AWAITING_TOPUP','PICKED_UP','DISPUTED')""")
                .param("u", user.id()).query(Integer.class).single();
        if (active > 0) {
            throw ApiException.conflict("ACTIVE_ORDER", "Finish or cancel your active orders first");
        }
        jdbc.sql("DELETE FROM device_token WHERE user_id = :u").param("u", user.id()).update();
        jdbc.sql("DELETE FROM live_activity_token WHERE user_id = :u").param("u", user.id()).update();
        jdbc.sql("DELETE FROM user_notification WHERE user_id = :u").param("u", user.id()).update();
        jdbc.sql("UPDATE agent_profile SET is_online = false, legal_name = NULL, bank_last4 = NULL, ifsc = NULL, lat = NULL, lng = NULL, located_at = NULL WHERE user_id = :u")
                .param("u", user.id()).update();
        String anon = "deleted-" + user.id();
        jdbc.sql("""
                UPDATE app_user SET status = 'DELETED', firebase_uid = :anon, email = :anonEmail, phone_e164 = NULL,
                       phone_verified = false, display_name = 'Deleted user', photo_url = NULL, gender = NULL,
                       updated_at = now()
                WHERE id = :id""")
                .param("anon", anon).param("anonEmail", anon + "@deleted.invalid").param("id", user.id()).update();
        audit(user.id(), "USER_DELETED", user.id(), null, null);
    }

    // ------------------------------------------------------------------ devices & Live Activity tokens

    public void registerDevice(UUID userId, String platform, String fcmToken, String appVersion) {
        jdbc.sql("""
                INSERT INTO device_token (id, user_id, platform, fcm_token, app_version)
                VALUES (:id, :u, :p, :t, :v)
                ON CONFLICT (fcm_token) DO UPDATE SET user_id = :u, platform = :p, app_version = :v, last_seen_at = now()""")
                .param("id", Ids.newId()).param("u", userId).param("p", platform).param("t", fcmToken).param("v", appVersion)
                .update();
    }

    public void unregisterDevice(UUID userId, String fcmToken) {
        jdbc.sql("DELETE FROM device_token WHERE user_id = :u AND fcm_token = :t").param("u", userId).param("t", fcmToken).update();
        // Sign-out on this phone: its order cards must not follow the account any more.
        jdbc.sql("DELETE FROM live_activity_token WHERE user_id = :u AND device_fcm_token = :t").param("u", userId)
                .param("t", fcmToken).update();
    }

    /**
     * Files an ActivityKit token (PLANS/07 §4.3). START tokens belong to the phone, UPDATE tokens to one activity of
     * one request. deviceToken is the phone's FCM token, which FCM needs next to the activity token.
     */
    @Transactional
    public void registerLiveActivity(UUID userId, UUID requestId, String platform, String kind, String token,
                                     String deviceToken, Integer version) {
        RequestRow request = null;
        if ("UPDATE".equals(kind)) {
            if (requestId == null) {
                throw ApiException.validation("requestId is required for UPDATE tokens");
            }
            // Serialize with delivery transitions. Either this token sees the new revision here,
            // or the transition commits after registration and its outbox update can find the token.
            request = requests.lock(requestId);
            if (!userId.equals(request.requesterId())) {
                throw ApiException.notFound();
            }
        } else {
            // A push-to-start token is not tied to an order; one per phone, replaced when iOS rotates it.
            requestId = null;
            if (deviceToken != null) {
                jdbc.sql("DELETE FROM live_activity_token WHERE user_id = :u AND kind = 'START' AND device_fcm_token = :d AND token <> :t")
                        .param("u", userId).param("d", deviceToken).param("t", token).update();
            }
        }
        UUID tokenId = jdbc.sql("""
                INSERT INTO live_activity_token (id, request_id, user_id, platform, kind, token, device_fcm_token)
                VALUES (:id, :r, :u, :p, :k, :t, :d)
                ON CONFLICT (token) DO UPDATE SET request_id = :r, user_id = :u, platform = :p, kind = :k,
                       device_fcm_token = coalesce(:d, live_activity_token.device_fcm_token) RETURNING id""")
                .param("id", Ids.newId()).param("r", requestId).param("u", userId).param("p", platform).param("k", kind)
                .param("t", token).param("d", deviceToken).query(UUID.class).single();
        if ("ios".equals(platform) && request != null && version != null && request.version() > version) {
            notifier.catchUpActivity(request, tokenId);
        }
    }

    public void unregisterLiveActivity(UUID userId, String token) {
        jdbc.sql("DELETE FROM live_activity_token WHERE user_id = :u AND token = :t").param("u", userId).param("t", token).update();
    }

    public void audit(UUID actorId, String action, UUID targetId, Object before, Object after) {
        jdbc.sql("""
                INSERT INTO audit_log (id, actor_id, action, target_type, target_id, before, after)
                VALUES (:id, :a, :action, 'user', :t, CAST(:b AS jsonb), CAST(:af AS jsonb))""")
                .param("id", Ids.newId()).param("a", actorId).param("action", action).param("t", targetId.toString())
                .param("b", before == null ? null : Json.write(before)).param("af", after == null ? null : Json.write(after))
                .update();
    }
}
