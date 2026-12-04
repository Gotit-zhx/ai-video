package com.yingdao.aicommerce.finance;

import java.math.BigDecimal;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import static com.yingdao.aicommerce.finance.FinanceData.*;

@Service
final class FinanceShopeeWalletReport {
    static final int PAGE_SIZE = 50;
    static final int EXPORT_LIMIT = 20_000;
    private final FinanceRepository repo;
    private final FinanceService finance;

    FinanceShopeeWalletReport(FinanceRepository repo, FinanceService finance) {
        this.repo = repo;
        this.finance = finance;
    }

    private record Rows(List<Map<String,Object>> shops, List<Map<String,Object>> groups, List<Map<String,Object>> selected,
                        List<Map<String,Object>> coverage, List<Map<String,Object>> states, List<Map<String,Object>> paid,
                        List<Map<String,Object>> details, long detailCount) {}
    private record ScopeQuery(String where, List<Object> args) {
        Object[] parameters(Object... extra) {
            var all = new ArrayList<>(args);
            Collections.addAll(all, extra);
            return all.toArray();
        }
    }

    Map<String,Object> report(Scope scope, Filter filter, boolean cny, String snapshot, int page, boolean export) {
        var raw = repo.readSnapshot(() -> read(scope, filter, page, export));
        var fxDates = new TreeSet<LocalDate>();
        if (cny) {
            raw.paid().forEach(row -> fxDates.add(day(row.get("business_date"))));
            raw.details().forEach(row -> fxDates.add(day(row.get("business_date"))));
        }
        var quote = cny ? finance.exchangeRates().historical(snapshot, fxDates) : null;
        var summary = summarize(filter, raw, quote);
        var shopsById = raw.shops().stream().collect(Collectors.toMap(row -> text(row.get("id")), row -> row));
        var details = new ArrayList<Map<String,Object>>();
        for (var payment : raw.details()) {
            var entry = new LinkedHashMap<>(payment);
            var shop = shopsById.get(text(entry.get("shop_id")));
            entry.put("shop_name", first(shop, "display_name", "name"));
            entry.put("timezone", shop.get("timezone"));
            entry.put("group_name", shop.get("group_name"));
            entry.put("occurred_at", instant(entry.get("occurred_at")).toString());
            if (quote != null) {
                var date = day(entry.get("business_date"));
                entry.put("display_amount", quote.convert(entry.get("amount"), text(entry.get("currency")), date));
                entry.put("fx_rate_date", quote.metadata(date).get("rateDate"));
            } else entry.put("display_amount", entry.get("amount"));
            details.add(entry);
        }
        var result = new LinkedHashMap<String,Object>();
        result.put("shops", raw.shops());
        result.put("groups", raw.groups());
        result.put("currencies", java.util.stream.Stream.concat(
            raw.shops().stream().map(row -> text(row.get("currency"))),
            raw.paid().stream().map(row -> text(row.get("currency")))).filter(value -> !value.isBlank()).distinct().sorted().toList());
        result.put("summary", summary);
        result.put("totals", totals(summary));
        result.put("coveredShops", summary.stream().filter(row -> Boolean.TRUE.equals(row.get("date_complete")))
            .map(row -> row.get("shop_id")).distinct().count());
        result.put("selectedShops", summary.stream().map(row -> row.get("shop_id")).distinct().count());
        result.put("details", details);
        result.put("detailCount", raw.detailCount());
        result.put("page", page);
        result.put("pageSize", PAGE_SIZE);
        result.put("firstDay", FinanceShopeeWalletSync.FIRST_DAY);
        if (quote != null) {
            result.put("fx", quote.metadata());
            if (export) result.put("fxEvidence", quote.evidence());
        }
        return result;
    }

    private Rows read(Scope scope, Filter filter, int page, boolean export) {
        var shops = finance.shops(scope).stream().filter(row -> "SHOPEE".equals(row.get("platform"))).toList();
        var groups = finance.groups(scope);
        var selected = shops.stream().filter(row -> FinanceGroups.matches(row, filter)).toList();
        if (selected.isEmpty()) return new Rows(shops, groups, selected, List.of(), List.of(), List.of(), List.of(), 0);
        var db = repo.jdbc();
        var query = window(scope, filter, selected);
        var coverage = db.queryForList("""
            SELECT w.shop_id,COUNT(*) covered_days,MIN(business_date) covered_from,MAX(business_date) covered_to
            FROM finance_shopee_wallet_coverage w WHERE
            """ + query.where() + " GROUP BY w.shop_id", query.parameters());
        var states = db.queryForList("""
            SELECT st.shop_id,st.status,st.last_success_at,st.error_message
            FROM finance_sync_states st WHERE st.organization_id=? AND st.channel=? AND st.shop_id IN (
            """ + marks(selected.size()) + ")", stateArgs(scope, selected));
        String payments = query.where() + " AND w.batch=''" +
            (filter.currency().isBlank() ? "" : " AND w.currency=?");
        Object[] paymentArgs = filter.currency().isBlank() ? query.parameters() : query.parameters(filter.currency());
        // Identical daily amounts can share a conversion without changing per-payment rounding.
        var paid = db.queryForList("""
            SELECT w.shop_id,w.currency,w.business_date,ABS(w.amount) unit_amount,COUNT(*) payments
            FROM finance_shopee_wallet_payments w WHERE
            """ + payments + " AND w.status='COMPLETED' AND w.money_flow='MONEY_OUT'" +
                " GROUP BY w.shop_id,w.currency,w.business_date,ABS(w.amount)", paymentArgs);
        if (!export && filter.shopId().isBlank()) return new Rows(shops, groups, selected, coverage, states, paid, List.of(), 0);
        long detailCount = Objects.requireNonNull(db.queryForObject(
            "SELECT COUNT(*) FROM finance_shopee_wallet_payments w WHERE " + payments, Long.class, paymentArgs));
        if (export && detailCount > EXPORT_LIMIT) throw bad("钱包付款明细超过 20,000 笔，请缩小日期或店铺范围后导出");
        int limit = export ? EXPORT_LIMIT : PAGE_SIZE;
        long offset = export ? 0 : (long)(page - 1) * PAGE_SIZE;
        var args = Arrays.copyOf(paymentArgs, paymentArgs.length + 2);
        args[paymentArgs.length] = limit;
        args[paymentArgs.length + 1] = offset;
        var details = db.queryForList("""
            SELECT w.shop_id,w.transaction_id,w.occurred_at,w.business_date,w.currency,w.amount,w.money_flow,w.status,w.transaction_type,w.description
            FROM finance_shopee_wallet_payments w WHERE
            """ + payments + " ORDER BY w.occurred_at DESC,w.shop_id,w.transaction_id DESC LIMIT ? OFFSET ?", args);
        return new Rows(shops, groups, selected, coverage, states, paid, details, detailCount);
    }

    private static ScopeQuery window(Scope scope, Filter filter, List<Map<String,Object>> shops) {
        var args = new ArrayList<Object>(List.of(scope.organizationId(), filter.start(), filter.end()));
        shops.forEach(shop -> args.add(shop.get("id")));
        return new ScopeQuery("w.organization_id=? AND w.business_date BETWEEN ? AND ? AND w.shop_id IN (" + marks(shops.size()) + ")", args);
    }

    private static Object[] stateArgs(Scope scope, List<Map<String,Object>> shops) {
        var args = new ArrayList<Object>(List.of(scope.organizationId(), FinanceShopeeWalletSync.CHANNEL));
        shops.forEach(shop -> args.add(shop.get("id")));
        return args.toArray();
    }
    private static String marks(int size) { return String.join(",", Collections.nCopies(size, "?")); }
    private static LocalDate day(Object value) { return LocalDate.parse(text(value)); }

    private List<Map<String,Object>> summarize(Filter filter, Rows raw, FinanceFx.Quote quote) {
        var coverage = raw.coverage().stream().collect(Collectors.toMap(row -> text(row.get("shop_id")), row -> row));
        var states = raw.states().stream().collect(Collectors.toMap(row -> text(row.get("shop_id")), row -> row));
        var rowsByShop = raw.paid().stream().collect(Collectors.groupingBy(row -> text(row.get("shop_id"))));
        var result = new ArrayList<Map<String,Object>>();
        long requested = ChronoUnit.DAYS.between(filter.start(), filter.end()) + 1;
        for (var shop : raw.selected()) {
            String id = text(shop.get("id")), nativeCurrency = text(shop.get("currency"));
            var groups = rowsByShop.getOrDefault(id, List.of());
            if (!filter.currency().isBlank() && !filter.currency().equals(nativeCurrency) && groups.isEmpty()) continue;
            var covered = coverage.getOrDefault(id, Map.of());
            long checked = number(covered.get("covered_days"));
            var state = states.getOrDefault(id, Map.of());
            var byCurrency = new TreeMap<String,Total>();
            if (quote != null) byCurrency.put("CNY", new Total());
            for (var source : groups) {
                String currency = text(source.get("currency"));
                BigDecimal unit = decimal(source.get("unit_amount"));
                var date = day(source.get("business_date"));
                int count = Math.toIntExact(number(source.get("payments")));
                BigDecimal amount = quote == null ? unit : quote.convert(unit, currency, date);
                byCurrency.computeIfAbsent(quote == null ? currency : "CNY", ignored -> new Total()).add(amount, count);
            }
            if (byCurrency.isEmpty()) byCurrency.put(filter.currency().isBlank() ? nativeCurrency : filter.currency(), new Total());
            for (var amount : byCurrency.entrySet()) {
                var row = new LinkedHashMap<String,Object>();
                row.put("shop_id", id);
                row.put("shop_name", first(shop, "display_name", "name"));
                row.put("region", shop.get("region"));
                row.put("group_name", shop.get("group_name"));
                row.put("currency", amount.getKey());
                row.put("covered_days", checked);
                row.put("requested_days", requested);
                row.put("date_complete", checked == requested);
                row.put("covered_from", checked == 0 ? null : text(covered.get("covered_from")));
                row.put("covered_to", checked == 0 ? null : text(covered.get("covered_to")));
                row.put("last_success_at", state.get("last_success_at"));
                String status = !text(shop.get("authorization_status")).equals("ACTIVE") ? "AUTH_REQUIRED"
                    : !Boolean.TRUE.equals(shop.get("enabled")) && number(shop.get("enabled")) != 1 ? "PAUSED" : text(state.get("status"));
                row.put("sync_status", status);
                row.put("sync_error", state.get("error_message"));
                row.put("amount", amount.getValue().amount(checked == requested));
                row.put("payments", checked == 0 ? null : amount.getValue().count);
                row.put("missing_rates", amount.getValue().missing);
                result.add(row);
            }
        }
        return result;
    }

    private static List<Map<String,Object>> totals(List<Map<String,Object>> rows) {
        var byCurrency = new TreeMap<String,List<Map<String,Object>>>();
        for (var row : rows) byCurrency.computeIfAbsent(text(row.get("currency")), ignored -> new ArrayList<>()).add(row);
        var result = new ArrayList<Map<String,Object>>();
        byCurrency.forEach((currency, peers) -> {
            var total = new LinkedHashMap<String,Object>();
            var amounts = peers.stream().map(row -> decimal(row.get("amount"))).filter(Objects::nonNull).toList();
            total.put("currency", currency);
            total.put("amount", amounts.isEmpty() ? null : amounts.stream().reduce(BigDecimal.ZERO, BigDecimal::add));
            total.put("payments", peers.stream().mapToLong(row -> number(row.get("payments"))).sum());
            total.put("partial", peers.stream().anyMatch(row -> !Boolean.TRUE.equals(row.get("date_complete")) || number(row.get("missing_rates")) > 0));
            result.add(total);
        });
        return result;
    }

    private static final class Total {
        private long count, missing;
        private BigDecimal sum = BigDecimal.ZERO;
        void add(BigDecimal amount, int entries) {
            count += entries;
            if (amount == null) missing += entries;
            else sum = sum.add(amount.multiply(BigDecimal.valueOf(entries)));
        }
        BigDecimal amount(boolean complete) {
            return count == 0 ? (complete ? BigDecimal.ZERO : null) : count == missing ? null : sum;
        }
    }
}
