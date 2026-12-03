package com.yingdao.aicommerce.finance;

import com.yingdao.aicommerce.shop.infrastructure.ShopeeOfficialClient;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static com.yingdao.aicommerce.finance.FinanceData.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="FINANCE_QA_JDBC", matches=".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FinanceShopeeWalletIntegrationTest {
    private final FinanceConfigurationIntegrationTest fixture = new FinanceConfigurationIntegrationTest();
    private static final Instant NOV_16 = Instant.parse("2026-11-15T19:00:00Z");
    private static final Instant NOV_17 = Instant.parse("2026-11-16T19:00:00Z");
    private static final String TOP_UP = "291223781234567890";
    private ShopeeOfficialClient shopee;
    private FinanceShopeeWalletSync sync;
    private FinanceShopeeWalletReport wallet;
    private String shop;

    @BeforeAll void migrate() throws Exception { fixture.migrate(); }
    @AfterAll void close() { fixture.closeDataSource(); }

    @BeforeEach void setup() {
        fixture.setup();
        shopee = mock(ShopeeOfficialClient.class);
        sync = new FinanceShopeeWalletSync(fixture.repo, new FinanceMarketplace(fixture.auth, shopee, null, fixture.repo));
        wallet = new FinanceShopeeWalletReport(fixture.repo, fixture.service);
        shop = fixture.groupedShop(fixture.owner, "10001", fixture.service.saveGroup(fixture.owner, null, "菲律宾组"));
    }

    @Test void publishesAfterLastPageAndOverlappingSyncUpdatesTheSamePayment() throws Exception {
        when(shopee.shopGetExact(eq(FinanceShopeeWalletSync.PATH), any(), anyMap())).thenAnswer(call -> {
            Map<?,?> q = call.getArgument(2);
            assertEquals(100, q.get("page_size"));
            assertEquals("wallet_wallet_payment", q.get("transaction_tab_type"));
            var from = Instant.ofEpochSecond(number(q.get("create_time_from"))).atZone(ZoneId.of("Asia/Manila")).toLocalDate();
            int page = (int)q.get("page_no");
            if (from.equals(LocalDate.of(2026, 11, 1))) {
                return page == 1
                    ? page(true, payment(TOP_UP, "SPM_DEDUCT", "PENDING", "-71904.10"))
                    : page(false, payment("291223781234567891", "SPM_DEDUCT", "COMPLETED", "-5.32"));
            }
            assertEquals(LocalDate.of(2026, 11, 14), from, "daily sync refreshes exactly the previous three local days");
            var to = Instant.ofEpochSecond(number(q.get("create_time_to"))).atZone(ZoneId.of("Asia/Manila")).toLocalDate();
            assertEquals(LocalDate.of(2026, 11, 16), to);
            return page(false, payment(TOP_UP, "SPM_DEDUCT", "COMPLETED", "-71904.10"),
                payment("291223781234567891", "SPM_DEDUCT", "COMPLETED", "-5.32"));
        });

        claim(NOV_16);
        assertNull(summary(15).get("amount"));
        assertTrue(rows(report(15).get("details")).isEmpty(), "a partial page chain must not leak into the report");

        claim(NOV_16);
        assertEquals(0, new BigDecimal("5.32").compareTo(decimal(summary(15).get("amount"))));
        assertEquals(2, rows(report(15).get("details")).size());
        assertEquals(1, number(summary(15).get("payments")));

        claim(NOV_17);
        assertEquals(0, new BigDecimal("71909.42").compareTo(decimal(summary(16).get("amount"))));
        assertEquals(2, number(summary(16).get("payments")));
        assertEquals(2, rows(report(16).get("details")).size());
        assertTrue(rows(report(16).get("details")).stream().anyMatch(row -> TOP_UP.equals(row.get("transaction_id"))));
        assertEquals(16, number(summary(16).get("covered_days")));
        assertTrue(rows(wallet.report(fixture.other, filter(16), false, null, 1, false).get("summary")).isEmpty());
        var download = new FinanceShopeeWalletController(wallet, fixture.controller()).export(
            Map.of("start","2026-11-01","end","2026-11-16","shopId",shop,"currency","PHP"), fixture.principal());
        try (var zip = new ZipInputStream(new ByteArrayInputStream(Objects.requireNonNull(download.getBody())))) {
            String paymentSheet = "";
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (entry.getName().equals("xl/worksheets/sheet2.xml")) {
                    paymentSheet = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
            assertTrue(paymentSheet.contains(">" + TOP_UP + "</t>"),"large Shopee transaction identifiers stay text in Excel");
            assertTrue(paymentSheet.contains("<v>-71904.100000</v>"),"the workbook keeps the signed source amount");
        }
    }

    @Test void invalidCategoryStaysUnknownAndACompletedEmptyWindowShowsZero() {
        var wrong = new LinkedHashMap<>(payment(TOP_UP, "SVS_PAYMENT_DEDUCT", "COMPLETED", "-100.00"));
        wrong.put("transaction_tab_type", "wallet_order_income");
        when(shopee.shopGetExact(anyString(), any(), anyMap())).thenReturn(page(false, wrong), page(false));
        claim(NOV_16);
        assertNull(summary(15).get("amount"));
        assertEquals("ERROR", summary(15).get("sync_status"));
        claim(NOV_16);
        assertEquals(0, BigDecimal.ZERO.compareTo(decimal(summary(15).get("amount"))));
        assertEquals(true, summary(15).get("date_complete"));
        assertEquals(0, number(summary(15).get("payments")));
    }

    @Test void walletPriorityMovesHistoricalPagesAheadWhenHistoryIsAllowed() {
        fixture.db.update("UPDATE finance_sync_states SET next_at=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 1 DAY)");
        fixture.db.update("""
            UPDATE finance_sync_states SET next_at=UTC_TIMESTAMP(6),
              priority_requested_at=UTC_TIMESTAMP(6),checkpoint_json=JSON_OBJECT('backfill',TRUE)
            WHERE shop_id=? AND channel='SHOPEE_WALLET'
            """,shop);
        fixture.db.update("""
            UPDATE finance_sync_states SET next_at=UTC_TIMESTAMP(6) WHERE shop_id=? AND channel='ORDER_LIVE'
            """,shop);
        var claims = new FinanceSyncClaims(fixture.repo);
        try (var recent = claims.claim(false)) {
            assertNotNull(recent);
            assertEquals("ORDER_LIVE",recent.row().get("channel"));
        }
        fixture.db.update("""
            UPDATE finance_sync_states SET lease_token=NULL,lease_until=NULL
            WHERE shop_id=? AND channel='ORDER_LIVE'
            """,shop);
        try (var urged = claims.claim(true)) {
            assertNotNull(urged);
            assertEquals("SHOPEE_WALLET",urged.row().get("channel"));
        }
    }

    private void claim(Instant now) {
        fixture.db.update("""
            UPDATE finance_sync_states SET lease_token='wallet-test',lease_until=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 1 HOUR)
            WHERE shop_id=? AND channel='SHOPEE_WALLET'
            """, shop);
        var row = fixture.db.queryForMap("""
            SELECT st.*,c.timezone,c.currency FROM finance_sync_states st JOIN finance_connections c ON c.id=st.shop_id
            WHERE st.shop_id=? AND st.channel='SHOPEE_WALLET'
            """, shop);
        sync.run(new Scope(text(row.get("organization_id")),text(row.get("user_id"))), row, now);
    }

    private Map<String,Object> payment(String id, String type, String status, String amount) {
        return Map.of("transaction_id", id, "transaction_tab_type", "wallet_wallet_payment",
            "transaction_type", type, "status", status, "money_flow", "MONEY_OUT", "amount", new BigDecimal(amount),
            "create_time", Instant.parse("2026-11-14T01:00:00Z").getEpochSecond(), "description", "Top Up");
    }
    @SafeVarargs
    private static Map<String,Object> page(boolean more, Map<String,Object>... payments) {
        return Map.of("response", Map.of("transaction_list", List.of(payments), "more", more));
    }
    private Filter filter(int end) {
        return new Filter(LocalDate.of(2026,11,1), LocalDate.of(2026,11,end), shop, "SHOPEE", "PHP", "day");
    }
    private Map<String,Object> report(int end) { return wallet.report(fixture.owner, filter(end), false, null, 1, false); }
    private Map<String,Object> summary(int end) { return rows(report(end).get("summary")).getFirst(); }
}
