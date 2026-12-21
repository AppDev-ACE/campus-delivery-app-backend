package com.example.delivery_backend.jobs;

import com.example.delivery_backend.agent.AgentService;
import com.example.delivery_backend.chat.ChatService;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.delivery.RequestAttachmentService;
import com.example.delivery_backend.delivery.PrintPdfService;
import com.example.delivery_backend.delivery.AgentFlowService;
import com.example.delivery_backend.delivery.RequestRepository;
import com.example.delivery_backend.delivery.RequestRow;
import com.example.delivery_backend.delivery.RequestService;
import com.example.delivery_backend.notification.Notifier;
import com.example.delivery_backend.notification.OutboxDispatcher;
import com.example.delivery_backend.payment.MoneyService;
import com.example.delivery_backend.payment.PaymentService;
import com.example.delivery_backend.payment.WebhookService;
import com.example.delivery_backend.pricing.QuoteService;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Timers and background work (PLANS/05 §5, PLANS/06 §7, PLANS/12 §3). Queues use per-row claims.
 * ShedLock also covers periodic scans and work that makes external calls outside a transaction.
 * Disable with app.jobs.enabled=false (e.g. in tests).
 */
@Component
@ConditionalOnProperty(name = "app.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class LifecycleJobs {

    private static final Logger log = LoggerFactory.getLogger(LifecycleJobs.class);

    private final JdbcClient jdbc;
    private final RequestRepository requests;
    private final RequestService requestService;
    private final AgentFlowService agentFlow;
    private final MoneyService money;
    private final Notifier notifier;
    private final OutboxDispatcher outbox;
    private final WebhookService webhooks;
    private final PaymentService payments;
    private final AgentService agents;
    private final QuoteService quotes;
    private final AppProperties props;
    private final TransactionTemplate tx;
    private final ChatService chat;
    private final RequestAttachmentService attachments;
    private final PrintPdfService printPdfs;

    public LifecycleJobs(JdbcClient jdbc, RequestRepository requests, RequestService requestService, MoneyService money,
                         Notifier notifier, OutboxDispatcher outbox, WebhookService webhooks, PaymentService payments,
                         AgentService agents, QuoteService quotes, AppProperties props, TransactionTemplate tx,
                         AgentFlowService agentFlow, ChatService chat, RequestAttachmentService attachments,
                         PrintPdfService printPdfs) {
        this.chat = chat;
        this.attachments = attachments;
        this.printPdfs = printPdfs;
        this.jdbc = jdbc;
        this.requests = requests;
        this.requestService = requestService;
        this.agentFlow = agentFlow;
        this.money = money;
        this.notifier = notifier;
        this.outbox = outbox;
        this.webhooks = webhooks;
        this.payments = payments;
        this.agents = agents;
        this.quotes = quotes;
        this.props = props;
        this.tx = tx;
    }

    private final AtomicBoolean draining = new AtomicBoolean();

    // A fixed-rate virtual-thread task stays independent of blocking fixed-delay jobs.
    @Scheduled(fixedRate = 200, initialDelay = 1000)
    public void dispatchRealtime() {
        if (draining.compareAndSet(false, true)) {
            try {
                guarded("realtime", outbox::dispatchRealtimeBatch);
            } finally {
                draining.set(false);
            }
        }
    }

    @Scheduled(fixedDelay = 1000, initialDelay = 5000)
    public void dispatchOutbox() {
        guarded("outbox", outbox::dispatchBatch);
    }

    @Scheduled(fixedDelay = 2000, initialDelay = 5000)
    public void processWebhooks() {
        guarded("webhooks", webhooks::processPending);
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 10_000)
    @SchedulerLock(name = "delivery-timers", lockAtLeastFor = "20s")
    public void timers() {
        guarded("payment-timeout", this::paymentTimeouts);
        guarded("open-expiry", this::openExpiry);
        guarded("topup-timeout", this::topupTimeouts);
        guarded("pickup-timer", this::pickupTimers);
        guarded("presence", agents::expirePresence);
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 60_000)
    @SchedulerLock(name = "reconcile", lockAtLeastFor = "4m", lockAtMostFor = "30m")
    public void reconcile() {
        guarded("reconcile", payments::reconcilePending);
    }

    @Scheduled(fixedDelay = 1_800_000, initialDelay = 120_000)
    @SchedulerLock(name = "kyc-poll", lockAtLeastFor = "25m", lockAtMostFor = "45m")
    public void kycPoll() {
        guarded("kyc-poll", agents::pollKyc);
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 300_000)
    @SchedulerLock(name = "retention", lockAtLeastFor = "50m", lockAtMostFor = "2h")
    public void cleanup() {
        guarded("cleanup", () -> quotes.deleteExpired()
                + jdbc.sql("DELETE FROM idempotency_key WHERE created_at < now() - interval '24 hours'").update()
                + jdbc.sql("DELETE FROM device_token WHERE last_seen_at < now() - interval '60 days'").update()
                + jdbc.sql("DELETE FROM outbox_event WHERE processed_at < now() - interval '30 days'").update()
                + jdbc.sql("DELETE FROM user_notification WHERE created_at < now() - interval '90 days'").update());
        // Retention (PLANS/09 §3): photo files first, then old chat rows.
        guarded("chat-image-expiry", chat::purgeExpiredImages);
        guarded("chat-retention", chat::purgeOldMessages);
        guarded("attachment-retention", attachments::purgeExpired);
        guarded("bill-photo-retention", attachments::purgeBillPhotos);
    }

    // Print files are private and large, so they go within minutes, not with the hourly cleanup.
    @Scheduled(fixedDelay = 300_000, initialDelay = 90_000)
    @SchedulerLock(name = "print-pdf-retention", lockAtLeastFor = "4m", lockAtMostFor = "30m")
    public void purgePrintPdfs() {
        guarded("print-pdf-retention", printPdfs::purgeExpired);
    }

    // ------------------------------------------------------------------ timers

    /** PAYMENT_PENDING for 15 min → CANCELLED. Nothing was charged; a late capture is auto-refunded (L15). */
    int paymentTimeouts() {
        return each("SELECT id FROM delivery_request WHERE status = 'PAYMENT_PENDING' AND created_at < now() - make_interval(secs => :s)",
                props.timers().paymentTimeout().toSeconds(), r -> {
                    UUID id = r.id();
                    if (!"PAYMENT_PENDING".equals(r.status())) {
                        return;
                    }
                    jdbc.sql("""
                            UPDATE delivery_request SET status = 'CANCELLED', cancelled_at = now(), cancel_reason = 'PAYMENT_TIMEOUT',
                                   cancelled_by = 'SYSTEM', version = version + 1, updated_at = now() WHERE id = :id""")
                            .param("id", id).update();
                    requests.event(id, "PAYMENT_PENDING", "CANCELLED", null, "SYSTEM", "payment timeout");
                });
    }

    /** OPEN for 20 min without an accept → EXPIRED + full refund (FR-R7). */
    int openExpiry() {
        return each("SELECT id FROM delivery_request WHERE status = 'OPEN' AND open_since < now() - make_interval(secs => :s)",
                props.timers().openExpiry().toSeconds(), r -> {
                    UUID id = r.id();
                    if (!"OPEN".equals(r.status())) {
                        return;
                    }
                    int expired = jdbc.sql("""
                            UPDATE delivery_request SET status = 'EXPIRED', cancelled_at = now(), cancel_reason = 'NO_AGENT',
                                   cancelled_by = 'SYSTEM', version = version + 1, updated_at = now()
                            WHERE id = :id AND open_since < now() - make_interval(secs => :s)""")
                            .param("id", id).param("s", props.timers().openExpiry().toSeconds()).update();
                    if (expired == 0) {
                        return;
                    }
                    requests.event(id, "OPEN", "EXPIRED", null, "SYSTEM", "no agent accepted in time");
                    money.refundAllRemaining(id, "EXPIRE");
                    notifier.expired(requests.find(id).orElseThrow());
                });
    }

    /** AWAITING_TOPUP for 10 min → CANCELLED + full refund, no strike (PLANS/04 §3.2). */
    int topupTimeouts() {
        return each("SELECT id FROM delivery_request WHERE status = 'AWAITING_TOPUP' AND topup_requested_at < now() - make_interval(secs => :s)",
                props.timers().topupTimeout().toSeconds(), r -> {
                    if ("AWAITING_TOPUP".equals(r.status()) && r.topupRequestedAt() != null
                            && !r.topupRequestedAt().plus(props.timers().topupTimeout()).isAfter(java.time.Instant.now())) {
                        requestService.cancelForTopup(r, "TOPUP_TIMEOUT", null, "SYSTEM");
                    }
                });
    }

    int pickupTimers() {
        List<UUID> ids = jdbc.sql("""
                SELECT id FROM delivery_request
                WHERE status = 'ACCEPTED' AND pickup_deadline_at IS NOT NULL
                  AND LEAST(pickup_reminder_at, pickup_deadline_at) <= now()
                ORDER BY LEAST(pickup_reminder_at, pickup_deadline_at) LIMIT 200""").query(UUID.class).list();
        return each(ids, agentFlow::checkPickupTimer);
    }

    private int each(String selectSql, long seconds, Consumer<RequestRow> action) {
        List<UUID> ids = jdbc.sql(selectSql + " LIMIT 200").param("s", seconds).query(UUID.class).list();
        return each(ids, action);
    }

    private int each(List<UUID> ids, Consumer<RequestRow> action) {
        int done = 0;
        for (UUID id : ids) {
            try {
                boolean claimed = Boolean.TRUE.equals(tx.execute(s -> {
                    var row = requests.claim(id);
                    row.ifPresent(action);
                    return row.isPresent();
                }));
                if (claimed) {
                    done++;
                }
            } catch (RuntimeException e) {
                log.error("Timer action failed for request {}", id, e);
            }
        }
        return done;
    }

    private void guarded(String name, java.util.function.IntSupplier job) {
        try {
            int n = job.getAsInt();
            if (n > 0 && !name.equals("outbox") && !name.equals("webhooks") && !name.equals("realtime")) {
                log.info("job {}: {} item(s)", name, n);
            }
        } catch (RuntimeException e) {
            log.error("job {} failed", name, e);
        }
    }
}
