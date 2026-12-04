package com.yingdao.aicommerce.finance;

import com.yingdao.aicommerce.shop.infrastructure.ShopeeOfficialClient;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import static com.yingdao.aicommerce.finance.FinanceData.*;

/** A claim fetches one page. A date window becomes visible only after its final page. */
final class FinanceShopeeWalletSync {
    static final String CHANNEL = "SHOPEE_WALLET";
    static final String PATH = "/api/v2/payment/get_wallet_transaction_list";
    static final String TAB = "wallet_wallet_payment";
    static final LocalDate FIRST_DAY = LocalDate.of(2026, 11, 1);
    private static final String STATE = "organization_id=? AND user_id=? AND shop_id=? AND channel='SHOPEE_WALLET' AND lease_token=?";
    private static final String PAYMENT_FIELDS = "organization_id,shop_id,transaction_id,batch,occurred_at,business_date,currency,amount,money_flow,status,transaction_type,description";
    private final FinanceRepository repo;
    private final FinanceMarketplace marketplace;

    FinanceShopeeWalletSync(FinanceRepository repo, FinanceMarketplace marketplace) {
        this.repo = repo;
        this.marketplace = marketplace;
    }

    record Window(LocalDate from, LocalDate to, int page, String batch, String zone, String currency, boolean backfill) {
        Map<String,Object> checkpoint() {
            ZoneId shopZone = ZoneId.of(zone);
            return Map.of("from", from.atStartOfDay(shopZone).toEpochSecond(),
                "to", to.plusDays(1).atStartOfDay(shopZone).toEpochSecond() - 1,
                "walletStart", from.toString(), "walletEnd", to.toString(), "page", page, "batch", batch,
                "zone", zone, "currency", currency, "backfill", backfill);
        }
        Window nextPage() { return new Window(from, to, Math.incrementExact(page), batch, zone, currency, backfill); }
        Window restart() { return new Window(from, to, 1, batch, zone, currency, backfill); }
    }
    record Payment(String id, Instant occurredAt, LocalDate date, BigDecimal amount,
                   String flow, String status, String type, String description) {}
    record Page(List<Payment> items, boolean more) {}

    void run(Scope scope, Map<String,Object> row, Instant now) {
        String shop = text(row.get("shop_id"));
        Object[] keys = {scope.organizationId(), scope.userId(), shop, row.get("lease_token")};
        Window window = null;
        ZoneId zone = ZoneId.of(text(row.get("timezone")));
        LocalDate today = now.atZone(zone).toLocalDate();
        Instant nextMorning = today.plusDays(1).atTime(3, 0).atZone(zone).toInstant();
        try {
            window = window(scope, row, today, zone);
            if (window == null) {
                release(keys, "SUCCESS", null, null, nextMorning, false);
                return;
            }
            var connection = marketplace.authorization.connection(scope, shop);
            var response = marketplace.shopee.shopGetExact(PATH, connection, request(window));
            publish(scope, keys, window, parse(response, window), now, today, nextMorning);
        } catch (RuntimeException failure) {
            retry(scope, keys, row, window, now, failure);
        }
    }

    private Window window(Scope scope, Map<String,Object> row, LocalDate today, ZoneId zone) {
        String shop = text(row.get("shop_id")), currency = text(row.get("currency"));
        Map<String,Object> saved = row.get("checkpoint_json") == null
            ? Map.of() : repo.read(text(row.get("checkpoint_json")));
        String batch = text(saved.get("batch"));
        if (!batch.isEmpty() && zone.getId().equals(saved.get("zone")) && currency.equals(saved.get("currency"))) {
            return new Window(LocalDate.parse(text(saved.get("walletStart"))), LocalDate.parse(text(saved.get("walletEnd"))),
                Math.toIntExact(number(saved.get("page"))), batch, zone.getId(), currency, Boolean.TRUE.equals(saved.get("backfill")));
        }
        // A shop configuration change invalidates any staged pages that used its former date or currency.
        if (!batch.isEmpty()) discard(scope, shop, batch);
        LocalDate yesterday = today.minusDays(1);
        if (yesterday.isBefore(FIRST_DAY)) return null;
        LocalDate covered = repo.jdbc().queryForObject("""
            SELECT MAX(business_date) FROM finance_shopee_wallet_coverage WHERE organization_id=? AND shop_id=?
            """, LocalDate.class, scope.organizationId(), shop);
        LocalDate first = covered == null ? FIRST_DAY : covered.plusDays(1);
        if (first.isAfter(yesterday)) {
            LocalDate pending = pendingDate(scope, shop, today, zone);
            return pending == null ? null : new Window(pending, pending, 1, UUID.randomUUID().toString(), zone.getId(), currency, false);
        }
        boolean backfill = covered == null || first.isBefore(yesterday.minusDays(2));
        if (!backfill) {
            first = yesterday.minusDays(today.getDayOfWeek() == DayOfWeek.MONDAY ? 13 : 2);
            if (first.isBefore(FIRST_DAY)) first = FIRST_DAY;
        }
        LocalDate last = first.plusDays(14);
        if (last.isAfter(yesterday)) last = yesterday;
        return new Window(first, last, 1, UUID.randomUUID().toString(), zone.getId(), currency, backfill);
    }

    private LocalDate pendingDate(Scope scope, String shop, LocalDate today, ZoneId zone) {
        return repo.jdbc().queryForObject("""
                SELECT MIN(p.business_date) FROM finance_shopee_wallet_payments p
                JOIN finance_shopee_wallet_coverage c USING(organization_id,shop_id,business_date)
                WHERE p.organization_id=? AND p.shop_id=? AND p.batch='' AND p.status IN ('INITIAL','PENDING','PROCESSING')
                  AND c.checked_at<?
            """, LocalDate.class, scope.organizationId(), shop, Timestamp.from(today.atStartOfDay(zone).toInstant()));
    }

    static Map<String,Object> request(Window window) {
        var range = window.checkpoint();
        return Map.of("create_time_from", range.get("from"), "create_time_to", range.get("to"),
            "page_no", window.page(), "page_size", 100, "transaction_tab_type", TAB);
    }

    static Page parse(Map<String,Object> envelope, Window window) {
        if (!text(envelope.get("warning")).isBlank()) throw bad("Shopee 钱包流水返回警告");
        Map<String,Object> response = map(envelope.get("response"));
        if (!(response.get("transaction_list") instanceof List<?> items) ||
                !(response.get("more") instanceof Boolean more) || (more && items.isEmpty()) || items.size() > 100) {
            throw bad("Shopee 钱包流水分页不完整");
        }
        var payments = new ArrayList<Payment>();
        ZoneId zone = ZoneId.of(window.zone());
        for (Object item : items) {
            var source = map(item);
            if (!TAB.equals(source.get("transaction_tab_type"))) throw bad("Shopee 未按钱包付款分类返回");
            String id = text(source.get("transaction_id"));
            String flow = text(source.get("money_flow"));
            String status = text(source.get("status"));
            String type = text(source.get("transaction_type"));
            BigDecimal amount = decimal(source.get("amount"));
            Instant occurredAt = Instant.ofEpochSecond(number(source.get("create_time")));
            LocalDate day = occurredAt.atZone(zone).toLocalDate();
            if (!id.matches("[0-9]{1,32}") || !Set.of("MONEY_IN", "MONEY_OUT").contains(flow) ||
                    !status.matches("[A-Z0-9_]{1,32}") || !type.matches("[A-Z0-9_]{1,96}") ||
                    day.isBefore(window.from()) || day.isAfter(window.to()) || amount == null ||
                    amount.stripTrailingZeros().scale() > 6 || amount.precision()-amount.scale() > 18) {
                throw bad("Shopee 钱包流水字段不完整或越过查询范围");
            }
            String description = text(source.get("description"));
            if (description.codePointCount(0, description.length()) > 512) {
                description = description.substring(0, description.offsetByCodePoints(0, 512));
            }
            payments.add(new Payment(id, occurredAt, day, amount, flow, status, type, description));
        }
        return new Page(payments, more);
    }

    private void publish(Scope scope, Object[] keys, Window window, Page page, Instant now, LocalDate today, Instant nextMorning) {
        String organization = scope.organizationId(), shop = text(keys[2]);
        repo.transaction(() -> {
            if (!canPublish(keys, window)) {
                release(keys, "READY", null, checkpoint(window), now, false);
                return null;
            }
            List<Object[]> values = page.items().stream().map(payment -> new Object[]{
                organization, shop, payment.id(), window.batch(), Timestamp.from(payment.occurredAt()), payment.date(),
                window.currency(), payment.amount(), payment.flow(), payment.status(), payment.type(), payment.description()
            }).toList();
            if (!values.isEmpty()) repo.jdbc().batchUpdate("INSERT INTO finance_shopee_wallet_payments(" + PAYMENT_FIELDS +
                ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?)", values);
            if (page.more()) {
                release(keys, "SYNCING", null, checkpoint(window.nextPage()), now, false);
                return null;
            }
            repo.jdbc().update("""
                INSERT INTO finance_shopee_wallet_payments(%s)
                SELECT p.organization_id,p.shop_id,p.transaction_id,'',p.occurred_at,p.business_date,
                    p.currency,p.amount,p.money_flow,p.status,p.transaction_type,p.description
                FROM finance_shopee_wallet_payments p WHERE p.organization_id=? AND p.shop_id=? AND p.batch=?
                ON DUPLICATE KEY UPDATE occurred_at=p.occurred_at,business_date=p.business_date,currency=p.currency,
                    amount=p.amount,money_flow=p.money_flow,status=p.status,transaction_type=p.transaction_type,description=p.description
                """.formatted(PAYMENT_FIELDS), organization, shop, window.batch());
            var days = window.from().datesUntil(window.to().plusDays(1))
                .map(day -> new Object[]{organization, shop, day, Timestamp.from(now)}).toList();
            repo.jdbc().batchUpdate("""
                INSERT INTO finance_shopee_wallet_coverage(organization_id,shop_id,business_date,checked_at)
                VALUES(?,?,?,?) AS observed ON DUPLICATE KEY UPDATE checked_at=observed.checked_at
                """, days);
            discard(scope, shop, window.batch());
            boolean moreWork = (window.backfill() && window.to().isBefore(today.minusDays(1))) ||
                pendingDate(scope, shop, today, ZoneId.of(window.zone())) != null;
            release(keys, "SUCCESS", null, null, moreWork ? now : nextMorning, true);
            return null;
        });
    }

    private boolean canPublish(Object[] keys, Window window) {
        var db = repo.jdbc();
        if (db.queryForList("""
            SELECT id FROM finance_connections WHERE organization_id=? AND user_id=? AND id=?
              AND enabled=TRUE AND status='ACTIVE' AND timezone=? AND currency=? FOR UPDATE
            """, keys[0], keys[1], keys[2], window.zone(), window.currency()).isEmpty()) return false;
        return !db.queryForList("SELECT shop_id FROM finance_sync_states WHERE " + STATE + " AND lease_until>UTC_TIMESTAMP(6) FOR UPDATE", keys).isEmpty();
    }

    private void retry(Scope scope, Object[] keys, Map<String,Object> row, Window window, Instant now, RuntimeException failure) {
        String code = failure instanceof ShopeeOfficialClient.ApiFailure api ? api.errorCode().toLowerCase(Locale.ROOT) : "";
        String upstream = text(failure.getMessage()).toLowerCase(Locale.ROOT);
        boolean limited = code.contains("limit") || upstream.contains("http 429") || upstream.contains("too many requests");
        boolean auth = code.contains("auth") || code.contains("permission") || code.contains("access_token") ||
            upstream.contains("授权已过期") || upstream.contains("重新连接") || upstream.contains("授权不可用");
        boolean unsupported = upstream.contains("only applicable for local shop") || upstream.contains("only available for local shop")
            || upstream.contains("cross-border shops are not supported");
        String message = unsupported ? "Shopee 钱包接口不支持此店铺类型" : auth ? "钱包接口授权不可用，请在财务店铺管理核对授权"
            : limited ? "Shopee 钱包接口限流，正在等待重试"
            : "Shopee 钱包流水暂未同步完成，稍后重试";
        long seconds = unsupported ? 604800 : auth ? 21600 : Math.min(3600, 60L << Math.min(6, number(row.get("failures"))));
        Instant retry = now.plusSeconds(limited ? Math.max(300, seconds) : seconds);
        repo.transaction(() -> {
            if (window != null && !canPublish(keys, window)) {
                release(keys, "READY", null, checkpoint(window), now, false);
                return null;
            }
            if (window != null) discard(scope, text(keys[2]), window.batch());
            if (limited) repo.jdbc().update("""
                UPDATE finance_api_pacing SET next_allowed_at=GREATEST(next_allowed_at,?)
                WHERE platform='SHOPEE' AND channel=?
                """, Timestamp.from(retry), CHANNEL);
            repo.jdbc().update("UPDATE finance_sync_states SET status=?,error_message=?,failures=failures+1," +
                    "checkpoint_json=?,next_at=?,lease_until=NULL,lease_token=NULL WHERE " + STATE,
                params(keys, unsupported ? "UNSUPPORTED" : auth ? "AUTH_REQUIRED" : limited ? "RATE_LIMITED" : "ERROR", message,
                    window == null ? null : checkpoint(window.restart()), Timestamp.from(retry)));
            return null;
        });
    }

    private String checkpoint(Window window) { return repo.write(window.checkpoint()); }
    private void discard(Scope scope, String shop, String batch) {
        repo.jdbc().update("DELETE FROM finance_shopee_wallet_payments WHERE organization_id=? AND shop_id=? AND batch=?",
            scope.organizationId(), shop, batch);
    }
    private void release(Object[] keys, String status, String error, String checkpoint, Instant next, boolean completed) {
        repo.jdbc().update("""
            UPDATE finance_sync_states SET status=?,error_message=?,checkpoint_json=?,next_at=?,failures=0,
                lease_token=NULL,lease_until=NULL,last_progress_at=UTC_TIMESTAMP(6),
                last_success_at=IF(?,UTC_TIMESTAMP(6),last_success_at)
            WHERE
            """ + STATE, params(keys, status, error, checkpoint, Timestamp.from(next), completed));
    }
    private static Object[] params(Object[] keys, Object... columns) {
        Object[] args = Arrays.copyOf(columns, columns.length + keys.length);
        System.arraycopy(keys, 0, args, columns.length, keys.length);
        return args;
    }
}
