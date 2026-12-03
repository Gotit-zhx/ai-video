package com.yingdao.aicommerce.finance;

import com.yingdao.aicommerce.auth.PlatformPrincipal;
import com.yingdao.aicommerce.common.api.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import static com.yingdao.aicommerce.finance.FinanceData.*;

@RestController
@RequestMapping("/api/v1/finance/shopee-wallet")
final class FinanceShopeeWalletController {
    private final FinanceShopeeWalletReport wallet;
    private final FinanceController guard;

    FinanceShopeeWalletController(FinanceShopeeWalletReport wallet, FinanceController guard) {
        this.wallet = wallet;
        this.guard = guard;
    }

    @ModelAttribute
    void authorize(@AuthenticationPrincipal PlatformPrincipal principal, HttpServletRequest request) {
        guard.authorize(principal, request);
    }

    @GetMapping
    public ApiResponse<?> list(@RequestParam Map<String,String> q, @AuthenticationPrincipal PlatformPrincipal principal) {
        int page;
        try { page = Math.max(1, Integer.parseInt(q.getOrDefault("page", "1"))); }
        catch (NumberFormatException invalid) { throw bad("页码不正确"); }
        return ApiResponse.ok(wallet.report(guard.s(principal), guard.filter(q), "CNY".equals(q.get("displayCurrency")), q.get("fxSnapshot"), page, false));
    }

    @GetMapping("/export")
    public ResponseEntity<byte[]> export(@RequestParam Map<String,String> q, @AuthenticationPrincipal PlatformPrincipal principal) {
        var filter = guard.filter(q);
        var report = wallet.report(guard.s(principal), filter, "CNY".equals(q.get("displayCurrency")), q.get("fxSnapshot"), 1, true);
        var sheets = new LinkedHashMap<String,List<List<String>>>();
        sheets.put("店铺汇总", sheet(report.get("summary"),
            List.of("店铺","站点","币种","已完成付款","笔数","已同步天数","筛选天数","缺汇率笔数","同步状态"),
            List.of("shop_name","region","currency","amount","payments","covered_days","requested_days","missing_rates","sync_status")));
        sheets.put("钱包付款明细", sheet(report.get("details"),
            List.of("店铺","分组","付款日期（当地）","交易时间（UTC）","交易号","交易类型","说明","原币","原币金额",
                "资金方向","状态","显示金额","汇率公布日"),
            List.of("shop_name","group_name","business_date","occurred_at","transaction_id","transaction_type","description","currency",
                "amount","money_flow","status","display_amount","fx_rate_date")));
        boolean cny = "CNY".equals(q.get("displayCurrency"));
        if (cny) sheets.put("历史汇率", sheet(report.get("fxEvidence"),
            List.of("付款业务日","汇率公布日","原币","1 原币兑人民币","来源"),
            List.of("businessDate","rateDate","currency","rate","provider")));
        sheets.put("统计范围", List.of(List.of("项目","内容"), List.of("开始日期",filter.start().toString()),
            List.of("结束日期",filter.end().toString()), List.of("展示币种",cny?"人民币":"原币"),
            List.of("付款口径","仅加总已完成的卖家余额付款流出。日历范围和覆盖以店铺当地付款日期为准。")));
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
            .cacheControl(CacheControl.noStore())
            .headers(headers -> headers.setContentDisposition(ContentDisposition.attachment()
                .filename("Shopee广告支出-" + filter.start() + "-" + filter.end() + ".xlsx", StandardCharsets.UTF_8).build()))
            .body(FinanceWorkbook.xlsx(sheets, Map.of("店铺汇总",Set.of(3,4,5,6,7),"钱包付款明细",Set.of(8,11))));
    }
    private static List<List<String>> sheet(Object source, List<String> headings, List<String> keys) {
        var result = new ArrayList<List<String>>();
        result.add(headings);
        for (var row : rows(source)) result.add(keys.stream().map(key -> text(row.get(key))).toList());
        return result;
    }
}
