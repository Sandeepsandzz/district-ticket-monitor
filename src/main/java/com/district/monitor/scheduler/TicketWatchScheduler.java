package com.district.monitor.scheduler;

import com.district.monitor.dto.AvailabilityCheckResult;
import com.district.monitor.entity.WatchRule;
import com.district.monitor.repository.WatchRuleRepository;
import com.district.monitor.service.DistrictScraperService;
import com.district.monitor.service.MultiChannelNotificationDispatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jsoup.nodes.Document;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;

@Component
public class TicketWatchScheduler {

    private static final Logger log = LoggerFactory.getLogger(TicketWatchScheduler.class);

    private final WatchRuleRepository repository;
    private final DistrictScraperService scraperService;
    private final MultiChannelNotificationDispatcher notificationDispatcher;
    private final int repeatIntervalMinutes;
    private final int maxAlertsPerWatch;
    private final boolean monitoringWindowEnabled;
    private final LocalTime monitoringStart;
    private final LocalTime monitoringEnd;
    private final ZoneId monitoringZone;
    private final ReentrantLock pollLock = new ReentrantLock();

    public TicketWatchScheduler(
            WatchRuleRepository repository,
            DistrictScraperService scraperService,
            MultiChannelNotificationDispatcher notificationDispatcher,
            int repeatIntervalMinutes,
            int maxAlertsPerWatch
    ) {
        this(repository, scraperService, notificationDispatcher, repeatIntervalMinutes, maxAlertsPerWatch,
                false, "08:00", "23:00", "Asia/Kolkata");
    }

    @Autowired
    public TicketWatchScheduler(
            WatchRuleRepository repository,
            DistrictScraperService scraperService,
            MultiChannelNotificationDispatcher notificationDispatcher,
            @Value("${notifications.persistent.repeat-interval-minutes:3}") int repeatIntervalMinutes,
            @Value("${notifications.persistent.max-alerts-per-watch:15}") int maxAlertsPerWatch,
            @Value("${district.monitoring-window.enabled:true}") boolean monitoringWindowEnabled,
            @Value("${district.monitoring-window.start:08:00}") String monitoringStart,
            @Value("${district.monitoring-window.end:23:00}") String monitoringEnd,
            @Value("${district.monitoring-window.zone:Asia/Kolkata}") String monitoringZone
    ) {
        this.repository = repository;
        this.scraperService = scraperService;
        this.notificationDispatcher = notificationDispatcher;
        this.repeatIntervalMinutes = Math.max(1, repeatIntervalMinutes);
        this.maxAlertsPerWatch = Math.max(1, maxAlertsPerWatch);
        this.monitoringWindowEnabled = monitoringWindowEnabled;
        this.monitoringStart = parseTime(monitoringStart, LocalTime.of(8, 0));
        this.monitoringEnd = parseTime(monitoringEnd, LocalTime.of(23, 0));
        this.monitoringZone = parseZone(monitoringZone);
    }

    @Scheduled(fixedDelayString = "${district.poll-interval-ms:120000}", initialDelayString = "${district.initial-delay-ms:0}")
    public int pollActiveWatches() {
        if (!isWithinMonitoringWindow()) {
            log.debug("Skipping automatic ticket poll outside monitoring window {}-{} {}", monitoringStart, monitoringEnd, monitoringZone);
            return 0;
        }
        return poll(repository.findByAcknowledgedFalse());
    }

    public int pollActiveWatchesForChat(String chatId) {
        if (chatId == null || chatId.isBlank()) return 0;
        return poll(repository.findByChatIdAndAcknowledgedFalse(chatId));
    }

    private boolean isWithinMonitoringWindow() {
        if (!monitoringWindowEnabled) return true;
        LocalTime now = LocalTime.now(monitoringZone);
        if (monitoringStart.equals(monitoringEnd)) return true;
        if (monitoringStart.isBefore(monitoringEnd)) {
            return !now.isBefore(monitoringStart) && now.isBefore(monitoringEnd);
        }
        return !now.isBefore(monitoringStart) || now.isBefore(monitoringEnd);
    }

    private LocalTime parseTime(String value, LocalTime fallback) {
        try { return LocalTime.parse(value); }
        catch (RuntimeException ignored) { return fallback; }
    }

    private ZoneId parseZone(String value) {
        try { return ZoneId.of(value); }
        catch (RuntimeException ignored) { return ZoneId.of("Asia/Kolkata"); }
    }

    private int poll(List<WatchRule> activeWatches) {
        if (!pollLock.tryLock()) {
            log.debug("Skipping ticket poll because another poll is already running.");
            return -1;
        }
        try {
            return pollActiveWatchesLocked(activeWatches);
        } finally {
            pollLock.unlock();
        }
    }

    private int pollActiveWatchesLocked(List<WatchRule> activeWatches) {
        if (activeWatches.isEmpty()) {
            return 0;
        }

        log.info("Polling District for {} unacknowledged watch rule(s)...", activeWatches.size());
        int notificationsSent = 0;
        Instant now = Instant.now();
        Map<String, Document> pageCache = new HashMap<>();

        for (WatchRule rule : activeWatches) {
            if (isPast(rule.getTargetDate())) {
                if (!rule.isArchived() || !"EXPIRED".equals(rule.getLastCheckStatus())) {
                    rule.setLastCheckStatus("EXPIRED");
                    rule.setLastCheckMessage("The selected show date has passed");
                    rule.setArchived(true);
                    rule.setArchivedAt(now);
                    rule.setAcknowledged(true);
                    repository.save(rule);
                }
                continue;
            }
            // 1. Respect Snooze window if user tapped "Snooze 15m"
            if (rule.getSnoozedUntil() != null && now.isBefore(rule.getSnoozedUntil())) {
                continue;
            }

            try {
                notificationsSent += notificationDispatcher.retryPending(rule);
                boolean pending = notificationDispatcher.hasPending(rule.getId());
                if (!pending && rule.getAlertCount() >= maxAlertsPerWatch && rule.isRepeatAlerts()) {
                    rule.setAcknowledged(true);
                    repository.save(rule);
                    continue;
                }
                if (!rule.isRepeatAlerts() && rule.getAlertCount() > 0) {
                    rule.setLastCheckStatus("NOTIFIED_ONCE");
                    rule.setLastCheckMessage(pending ? "Notification sent; retrying other channels" : "One-time alert sent");
                    repository.save(rule);
                    continue;
                }
                Thread.sleep(ThreadLocalRandom.current().nextLong(400, 1500));

                AvailabilityCheckResult result = scraperService.checkWatchRule(rule, pageCache);
                rule.setLastCheckedAt(Instant.now());
                rule.setLastCheckStatus(result.checkStatus());
                rule.setLastCheckMessage(result.checkMessage());
                repository.save(rule);

            // Cache discovered movie URL if valid movie page (not seat-layout or root /movies)
            if (rule.getMovieUrl() == null && result.bookingUrl() != null && result.bookingUrl().contains("-movie-tickets-")) {
                rule.setMovieUrl(result.bookingUrl());
                repository.save(rule);
            }

            String fingerprint = result.isAvailable() ? availabilityFingerprint(result) : null;
            boolean changed = fingerprint != null && !fingerprint.equals(rule.getLastAvailabilityFingerprint());
            if (result.isAvailable() && !changed) {
                rule.setLastCheckStatus("UNCHANGED");
                rule.setLastCheckMessage("Matching availability is unchanged; no duplicate alert sent");
                repository.save(rule);
                continue;
            }
            if (!result.isAvailable() && ("NO_MATCH".equals(result.checkStatus())
                    || "UNKNOWN".equals(result.checkStatus()) || "ERROR".equals(result.checkStatus()))) {
                rule.setLastAvailabilityFingerprint(null);
                repository.save(rule);
            }

            boolean cooldown = rule.getLastAlertedAt() != null
                    && now.isBefore(rule.getLastAlertedAt().plus(repeatIntervalMinutes, ChronoUnit.MINUTES));
            if (result.isAvailable() && changed && !pending && !cooldown && (rule.isRepeatAlerts() || rule.getAlertCount() == 0)) {
                int currentAttempt = rule.getAlertCount() + 1;
                String theatresStr = result.matchedTheatres().isEmpty()
                        ? (rule.getTheatreName() != null ? rule.getTheatreName() : "Open in City")
                        : String.join(", ", result.matchedTheatres().stream().limit(3).toList());

                String screensStr = (result.matchedScreens() != null && !result.matchedScreens().isEmpty())
                        ? String.join(", ", result.matchedScreens().stream().distinct().limit(4).toList())
                        : ((rule.getScreenFilter() != null && !rule.getScreenFilter().equalsIgnoreCase("ANY"))
                            ? rule.getScreenFilter() : "Any Screen");

                String showtimesStr = result.matchedShowtimes().isEmpty()
                        ? "Multiple Showtimes"
                        : String.join(", ", result.matchedShowtimes().stream().limit(5).toList());

                String htmlMsg = """
                        🚨 <b>TICKETS AVAILABLE ON DISTRICT! (Alert #%d/%d)</b>

                        🎬 <b>Movie:</b> %s
                        🏙 <b>City:</b> %s
                        🏛 <b>Theatres:</b> %s
                        🖥 <b>Screen:</b> %s
                        🕒 <b>Showtimes:</b> %s
                        📅 <b>Date:</b> %s

                        <i>Tap <b>Acknowledge &amp; Stop Alerts</b> below once you've seen this!</i>
                        """.formatted(
                        currentAttempt,
                        maxAlertsPerWatch,
                        escapeHtml(rule.getMovieName()),
                        escapeHtml(rule.getCity().toUpperCase()),
                        escapeHtml(theatresStr),
                        escapeHtml(screensStr),
                        escapeHtml(showtimesStr),
                        escapeHtml(rule.getTargetDate())
                );

                String plainMsg = "TICKETS AVAILABLE: %s in %s | Theatre: %s | Screen: %s | Showtimes: %s | Date: %s"
                        .formatted(rule.getMovieName(), rule.getCity().toUpperCase(), theatresStr, screensStr, showtimesStr,
                                rule.getTargetDate());

                if (notificationDispatcher.queueAlert(rule, htmlMsg, plainMsg, result.bookingUrl(), showtimesStr)) {
                    int accepted = notificationDispatcher.retryPending(rule);
                    if (accepted > 0) {
                        rule.setLastAvailabilityFingerprint(fingerprint);
                        repository.save(rule);
                    }
                    notificationsSent += accepted;
                } else {
                    rule.setLastCheckStatus("DELIVERY_UNAVAILABLE");
                    rule.setLastCheckMessage("Tickets found, but no notification channel is enabled");
                    repository.save(rule);
                }
            }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.warn("Ticket poll failed for watch #{} (movie={}): {}. Continuing with remaining watches.",
                        rule.getId(), rule.getMovieName(), e.getMessage());
            }
        }
        return notificationsSent;
    }

    private boolean isPast(String date) {
        if (date == null || date.isBlank() || "ANY".equalsIgnoreCase(date)) return false;
        try { return LocalDate.parse(date).isBefore(LocalDate.now(ZoneId.of("Asia/Kolkata"))); }
        catch (DateTimeParseException e) { return false; }
    }

    private String escapeHtml(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private String availabilityFingerprint(AvailabilityCheckResult result) {
        List<String> values = new ArrayList<>();
        values.add(safe(result.matchedDate()));
        values.addAll(sorted(result.matchedTheatres()));
        values.addAll(sorted(result.matchedScreens()));
        values.addAll(sorted(result.matchedShowtimes()));
        values.add(safe(result.bookingUrl()));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(String.join("|", values).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte item : digest) hex.append(String.format("%02x", item));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private List<String> sorted(List<String> values) {
        if (values == null) return List.of();
        List<String> copy = values.stream().filter(java.util.Objects::nonNull).map(String::trim)
                .filter(value -> !value.isBlank()).distinct().toList();
        List<String> sorted = new ArrayList<>(copy);
        Collections.sort(sorted, String.CASE_INSENSITIVE_ORDER);
        return sorted;
    }

    private String safe(String value) { return value == null ? "" : value.trim(); }
}
