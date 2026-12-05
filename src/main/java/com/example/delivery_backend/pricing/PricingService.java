package com.example.delivery_backend.pricing;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.common.Json;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** Versioned pricing per college (PLANS/04 §1.4): the newest version whose effective_from has passed. */
@Service
public class PricingService {

    public record Versioned(int version, PricingConfig config) {
    }

    private final JdbcClient jdbc;

    public PricingService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Versioned current(UUID collegeId) {
        return jdbc.sql("""
                SELECT version, config::text FROM pricing_config
                WHERE college_id = :c AND effective_from <= now()
                ORDER BY version DESC LIMIT 1""")
                .param("c", collegeId)
                .query((rs, n) -> new Versioned(rs.getInt(1), Json.read(rs.getString(2), PricingConfig.class)))
                .optional()
                .orElseThrow(() -> ApiException.unavailable("PRICING_NOT_CONFIGURED", "Pricing is not set up for this college"));
    }

    public PricingConfig version(UUID collegeId, int version) {
        return jdbc.sql("SELECT config::text FROM pricing_config WHERE college_id = :c AND version = :v")
                .param("c", collegeId).param("v", version)
                .query((rs, n) -> Json.read(rs.getString(1), PricingConfig.class))
                .single();
    }

    public List<Versioned> history(UUID collegeId) {
        return jdbc.sql("SELECT version, config::text FROM pricing_config WHERE college_id = :c ORDER BY version DESC")
                .param("c", collegeId)
                .query((rs, n) -> new Versioned(rs.getInt(1), Json.read(rs.getString(2), PricingConfig.class)))
                .list();
    }

    /** Saves a new version; existing orders keep the version they were quoted with. */
    @Transactional
    public int publish(UUID collegeId, PricingConfig config, java.time.Instant effectiveFrom, UUID adminId) {
        config.validate();
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('pricing:' || :c))").param("c", collegeId.toString()).query().singleRow();
        int next = jdbc.sql("SELECT coalesce(max(version), 0) + 1 FROM pricing_config WHERE college_id = :c")
                .param("c", collegeId).query(Integer.class).single();
        jdbc.sql("""
                INSERT INTO pricing_config (id, college_id, version, effective_from, config, created_by)
                VALUES (:id, :c, :v, :ef, CAST(:cfg AS jsonb), :by)""")
                .param("id", Ids.newId()).param("c", collegeId).param("v", next)
                .param("ef", com.example.delivery_backend.common.Db.ts(effectiveFrom))
                .param("cfg", Json.write(config)).param("by", adminId)
                .update();
        return next;
    }
}
