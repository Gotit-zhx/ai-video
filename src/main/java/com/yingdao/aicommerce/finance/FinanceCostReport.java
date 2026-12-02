package com.yingdao.aicommerce.finance;

import java.math.BigDecimal;
import java.util.*;
import static com.yingdao.aicommerce.finance.FinanceData.*;

/** Deduplicates related orders before summing standard costs; never changes statement reconciliation. */
public final class FinanceCostReport {
    final FinanceRepository repo;
    public FinanceCostReport(FinanceRepository repo){this.repo=repo;}
    static String confirmed(String a){return a+".kind='SETTLEMENT' AND "+a+".source='API' AND "+a+".status='SETTLED' AND "+a+".order_id IS NOT NULL AND "+a+".order_id<>''";}
    static String firstSettlement(String a,boolean oneTransaction){
        return firstSettlementIdentity(a,oneTransaction)+" AND "+FinanceOrderCharges.normalOrder(a);
    }
    static String firstSettlementIdentity(String a,boolean oneTransaction){
        return confirmed(a)+" AND ("+a+".platform<>'TIKTOK_SHOP' OR "+a+".category='ORDER')"
            +" AND NOT EXISTS (SELECT 1 FROM finance_records earlier FORCE INDEX(idx_finance_settled_order)"
            +" WHERE earlier.organization_id="+a+".organization_id AND earlier.shop_id="+a+".shop_id"
            +" AND earlier.kind='SETTLEMENT' AND earlier.order_id="+a+".order_id AND earlier.source='API' AND earlier.status='SETTLED'"
            +" AND (earlier.platform<>'TIKTOK_SHOP' OR earlier.category='ORDER')"
            +" AND (earlier.record_date<"+a+".record_date"
            +(oneTransaction?" OR (earlier.record_date="+a+".record_date AND earlier.id<"+a+".id)":"")+"))";
    }
    static String hasSettlement(String a,String order){
        return "EXISTS (SELECT 1 FROM finance_records settled WHERE settled.organization_id="+a+".organization_id"
            +" AND settled.shop_id="+a+".shop_id AND settled.order_id="+order+" AND "+confirmed("settled")+")";
    }
    static String scopeKind(String kind,boolean record){
        String value=text(kind).toUpperCase(Locale.ROOT);
        if(!record&&value.equals("REFUND"))return "REFUND_SETTLED";
        // A bill can contain orders assigned to another reporting month. Period costs
        // follow the orders' first settlement, while an explicit bill retains drilldown.
        return !record&&Set.of("","ALL","ORDER","SETTLED_ORDER","BILL","RECONCILIATION","FEE","COST","AD","AD_GMV").contains(value)?"SETTLED_ORDER":value;
    }
    static final String PRICE_REVIEW="PRICE_REVIEW";
    static String costStatus(String value){
        String selected=text(value).toUpperCase(Locale.ROOT);if(selected.isBlank())return "ALL";
        if(!Set.of("ALL","PENDING",PRICE_REVIEW).contains(selected))throw bad("成本状态筛选不正确");
        return selected;
    }
    /** The saved issue is present in historical snapshots. An order with another issue still needs missing cost data. */
    static String zeroPriceReview(String cost){
        return """
            CASE WHEN %1$s.status='INCOMPLETE' THEN COALESCE(
              JSON_CONTAINS(JSON_ARRAY('%2$s'), JSON_EXTRACT(%1$s.data_json,'$.lines[*].issue')),0)
            ELSE 0 END
            """.formatted(cost,FinanceOrderCosts.ZERO_PRICE_ISSUE).strip();
    }
    /** Applied before pagination and in both export paths. Product recalculations supersede stored status. */
    static String costStatusWhere(String value){
        String selected=costStatus(value);
        if(selected.equals("ALL"))return "";
        String queued="EXISTS (SELECT 1 FROM finance_order_cost_jobs j WHERE j.order_record_id=x.order_record_id AND j.priority<2)";
        String cost="SELECT 1 FROM finance_order_costs filter_cost WHERE filter_cost.order_record_id=x.order_record_id AND ";
        String review=zeroPriceReview("filter_cost")+"=1";
        return selected.equals(PRICE_REVIEW)
            ?" WHERE NOT "+queued+" AND EXISTS ("+cost+review+")"
            :" WHERE ("+queued+" OR NOT EXISTS ("+cost+"(filter_cost.status IN ('READY','ESTIMATED','EXCLUDED') OR "+review+")))";
    }
    static final String AGGREGATE="""
        COUNT(*) order_count,
        COALESCE(SUM(lc.amount_cny),0) label_cost_cny,
        COALESCE(SUM(lc.pending_count),0) charges_pending,
        SUM(CASE WHEN lc.order_id IS NOT NULL THEN 1 ELSE 0 END) label_matched_count,
        SUM(CASE WHEN lc.order_id IS NULL THEN 1 ELSE 0 END) label_missing_count,
        SUM(CASE WHEN x.order_record_id IS NULL THEN 1 ELSE 0 END) missing_order_count,
        SUM(CASE WHEN j.order_record_id IS NOT NULL THEN 1 ELSE 0 END) queued_count,
        SUM(CASE WHEN j.priority<2 THEN 1 ELSE 0 END) product_queued_count,
        SUM(CASE WHEN j.priority=2 THEN 1 ELSE 0 END) label_queued_count,
        SUM(CASE WHEN (j.order_record_id IS NULL OR j.priority=2) AND c.status='EXCLUDED' THEN 1 ELSE 0 END) excluded_count,
        SUM(CASE WHEN (j.order_record_id IS NULL OR j.priority=2) AND c.status IN ('READY','ESTIMATED') THEN 1 ELSE 0 END) ready_count,
        SUM(CASE WHEN (j.order_record_id IS NULL OR j.priority=2) AND c.cost_basis='ERP_ACTUAL' THEN 1 ELSE 0 END) actual_count,
        SUM(CASE WHEN (j.order_record_id IS NULL OR j.priority=2) AND c.status='ESTIMATED' THEN 1 ELSE 0 END) estimated_count,
        SUM(CASE WHEN (j.order_record_id IS NULL OR j.priority=2) AND c.status IN ('READY','ESTIMATED','EXCLUDED') THEN 0 ELSE 1 END) pending_count,
        COALESCE(SUM(CASE WHEN j.order_record_id IS NULL OR j.priority=2 THEN c.known_amount_cny END),0) known_amount_cny,
        COALESCE(SUM(CASE WHEN (j.order_record_id IS NULL OR j.priority=2)
          AND c.status NOT IN ('READY','ESTIMATED','EXCLUDED') THEN c.known_amount_cny END),0) pending_known_amount_cny,
        CASE WHEN SUM(CASE WHEN (j.order_record_id IS NULL OR j.priority=2) AND c.status IN ('READY','ESTIMATED','EXCLUDED') THEN 0 ELSE 1 END)=0
          THEN COALESCE(SUM(c.amount_cny),0) END amount_cny
        """;
    private static final String REVIEW_AGGREGATE=AGGREGATE+("""
        , SUM(CASE WHEN (j.order_record_id IS NULL OR j.priority=2) AND %1$s=1 THEN 1 ELSE 0 END) price_review_count
        , COALESCE(SUM(CASE WHEN (j.order_record_id IS NULL OR j.priority=2) AND %1$s=1
            THEN c.known_amount_cny END),0) price_review_known_amount_cny
        """).formatted(zeroPriceReview("c"));
    static String related(String kind){
        return related(kind,"finance_records r FORCE INDEX(idx_finance_company_kind_date)");
    }
    private static String related(String kind,String settlementSource){
        if("SAMPLE_SETTLED".equals(kind))return related("SETTLED_ORDER")
            +"o.platform='TIKTOK_SHOP' AND (JSON_UNQUOTE(JSON_EXTRACT(o.raw_json,'$.order_type'))='SELLER_FUND_FREE_SAMPLE'"
            +" OR LOWER(JSON_UNQUOTE(JSON_EXTRACT(o.raw_json,'$.is_sample_order')))='true') AND ";
        if("REFUND_SETTLED".equals(kind))return """
            SELECT DISTINCT o.id order_record_id,r.organization_id,r.shop_id,r.order_id reference,r.record_date settlement_date
            FROM finance_records r LEFT JOIN finance_records o
              ON o.organization_id=r.organization_id AND o.shop_id=r.shop_id
              AND o.kind='ORDER' AND o.source='API' AND o.order_id=r.order_id
            WHERE
            """+firstSettlement("r",false)+" AND EXISTS (SELECT 1 FROM finance_records refund"
                +" WHERE refund.organization_id=r.organization_id AND refund.shop_id=r.shop_id"
                +" AND refund.order_id=r.order_id AND refund.kind='REFUND' AND refund.source='API') AND ";
        if("SETTLED_ORDER".equals(kind))return """
            SELECT DISTINCT o.id order_record_id,r.organization_id,r.shop_id,r.order_id reference,r.record_date settlement_date
            FROM finance_records r LEFT JOIN finance_records o
              ON o.organization_id=r.organization_id AND o.shop_id=r.shop_id
              AND o.kind='ORDER' AND o.source='API' AND o.order_id=r.order_id
            WHERE
            """+firstSettlement("r",false)+" AND ";
        if(!Set.of("REFUND","SETTLEMENT","PENDING","BILL","RECONCILIATION").contains(kind))
            return "SELECT DISTINCT r.id order_record_id,r.organization_id,r.shop_id,r.order_id reference FROM finance_records r WHERE r.kind='ORDER' AND "+hasSettlement("r","r.order_id")+" AND "+FinanceOrderCharges.normalOrder("r")+" AND ";
        if(Set.of("BILL","RECONCILIATION").contains(kind))return """
            SELECT DISTINCT o.id order_record_id,r.organization_id,r.shop_id,COALESCE(NULLIF(t.order_id,''),r.external_id) reference
            FROM finance_records r LEFT JOIN finance_records t
              ON t.organization_id=r.organization_id AND t.shop_id=r.shop_id AND t.kind='SETTLEMENT'
              AND t.source='API' AND t.statement_id=r.external_id
            LEFT JOIN finance_records o ON o.organization_id=r.organization_id AND o.shop_id=r.shop_id
              AND o.kind='ORDER' AND o.source='API' AND o.order_id=t.order_id
            WHERE r.kind='BILL' AND
            """+firstSettlement("t",true)+" AND ";
        // Confirmed settlements require a nonempty order_id. Selecting a redundant
        // external_id fallback would force a clustered-row read for every order.
        boolean settlement=kind.equals("SETTLEMENT");
        return """
            SELECT DISTINCT o.id order_record_id,r.organization_id,r.shop_id,%s reference
            FROM %s LEFT JOIN finance_records o %s
              ON o.organization_id=r.organization_id AND o.shop_id=r.shop_id
              AND o.kind='ORDER' AND o.source='API' AND o.order_id=r.order_id
            WHERE r.kind='%s' AND
            """.formatted(settlement?"r.order_id":"COALESCE(NULLIF(r.order_id,''),r.external_id)",
                settlement?settlementSource:"finance_records r",
                settlement?"FORCE INDEX(idx_finance_settled_order)":"",kind)
                +(kind.equals("PENDING")?"1=0":settlement?firstSettlement("r",false):hasSettlement("r","r.order_id"))+" AND "+FinanceOrderCharges.normalOrder("r")+" AND ";
    }
    public Map<String,Object> summary(Scope scope,Filter filter,String kind){
        String selected=scopeKind(kind,false);
        var result=summary(scope,filter,selected,repo.query(scope,filter,"r"),false);
        markPriceScans(scope,filter,result);
        if("SETTLED_ORDER".equals(selected))new FinanceActualCosts(repo).attachReturns(scope,filter,result);
        return result;
    }
    Map<String,Object> reportSummary(Scope scope,Filter filter,String kind){
        if(!repo.costProgressMode(scope).separated())return summary(scope,filter,kind);
        String selected=scopeKind(kind,false);
        var result=summary(scope,filter,selected,repo.query(scope,filter,"r"),false,true);
        if("SETTLED_ORDER".equals(selected))new FinanceActualCosts(repo).attachReturns(scope,filter,result);
        return result;
    }

    /** Read first-settled orders and their cost snapshots once for every dashboard metric. */
    List<Map<String,Object>> dashboardFacts(Scope scope,Filter filter){
        var previous=repo.readDashboardOrderFacts(scope,filter);
        if(previous.isPresent())return previous.get();
        boolean separated=repo.costProgressMode(scope).separated();
        var facts=repo.aggregateSettlementRecords(scope,filter,(source,part)->repo.jdbc().queryForList("""
            SELECT r.shop_id,r.record_date,o.record_date fx_date,r.currency settlement_currency,o.currency,'ORDER' kind,'' category,
              o.status,COUNT(o.id) records,COUNT(o.amount) known_amounts,COUNT(o.revenue) known_revenues,
              SUM(o.amount) amount,SUM(o.revenue) revenue,SUM(o.impressions) impressions,
              SUM(o.clicks) clicks,SUM(o.conversions) conversions,
            """+AGGREGATE.replace("x.order_record_id","o.id")+"""
            FROM %s
            LEFT JOIN finance_records o FORCE INDEX(idx_finance_settled_order)
              ON o.organization_id=r.organization_id AND o.shop_id=r.shop_id AND o.order_id=r.order_id
              AND o.kind='ORDER' AND o.source='API'
            LEFT JOIN finance_order_costs c ON c.order_record_id=o.id
            """.formatted(source)+FinancePublishedCosts.jobJoin("o.id",separated)+FinanceLabelCosts.join("r.organization_id","r.shop_id","r.order_id")+" WHERE "+firstSettlement("r",true)+" AND "+part.where()
                +" GROUP BY r.shop_id,r.record_date,o.record_date,r.currency,o.currency,o.status",part.args().toArray()));
        var sums=new LinkedHashSet<>(FinanceFxDates.LEDGER_SUMS);sums.addAll(COST_SUMS);sums.add("amount_cny");
        return FinanceFxDates.split(facts,FinanceFxDates.costs(repo,scope,filter,"SETTLED_ORDER",separated),FinanceFxDates.COST_KEYS,new ArrayList<>(sums),"order_count","cost_fx_date");
    }
    Map<String,Object> dashboardSummary(Scope scope,Filter filter,List<Map<String,Object>> facts){
        var byShop=new LinkedHashMap<String,Map<String,Object>>();
        for(var row:facts){
            if(!filter.currency().isBlank()&&!filter.currency().equals(row.get("settlement_currency")))continue;
            var shop=byShop.computeIfAbsent(text(row.get("shop_id")),id->new LinkedHashMap<>(Map.of("shop_id",id)));
            for(String field:COST_SUMS){var value=decimal(row.get(field));if(value!=null)shop.merge(field,value,(a,b)->((BigDecimal)a).add((BigDecimal)b));}
        }
        byShop.values().forEach(row->row.put("amount_cny",number(row.get("pending_count"))==0?row.get("known_amount_cny"):null));
        boolean separated=repo.costProgressMode(scope).separated();
        var result=summary(scope,"SETTLED_ORDER",new ArrayList<>(byShop.values()),separated);
        if(!separated)markPriceScans(scope,filter,result);
        new FinanceActualCosts(repo).attachReturns(scope,filter,result);
        return result;
    }
    static final List<String> COST_SUMS=List.of("order_count","missing_order_count","excluded_count","ready_count","actual_count","estimated_count","pending_count","queued_count","product_queued_count","label_queued_count","known_amount_cny","pending_known_amount_cny","label_cost_cny","charges_pending","label_matched_count","label_missing_count");
    private static final List<String> SCOPED_COST_SUMS=java.util.stream.Stream.concat(
        COST_SUMS.stream(),java.util.stream.Stream.of("price_review_count","price_review_known_amount_cny")).toList();
    /** Costs stay CNY facts; the display projection uses each order's first settlement day. */
    static void displayAmounts(Map<String,Object> summary,List<Map<String,Object>> daily,String currency,FinanceFx.Quote quote){
        String target=currency==null||currency.isBlank()?"CNY":currency;
        if(quote!=null)quote.preload(daily.stream().map(FinanceCostReport::costDate).filter(Objects::nonNull).toList());
        var perShop=new HashMap<String,List<Map<String,Object>>>();daily.forEach(row->perShop.computeIfAbsent(text(row.get("shop_id")),k->new ArrayList<>()).add(row));
        for(var row:rows(summary.get("shops")))displayCostRow(row,perShop.getOrDefault(text(row.get("shop_id")),List.of()),target,quote);
        displayCostRow(map(summary.get("total")),daily,target,quote);summary.put("displayCurrency",target);
        if(quote!=null)summary.put("fx",quote.metadata());
    }
    private static void displayCostRow(Map<String,Object> out,List<Map<String,Object>> daily,String currency,FinanceFx.Quote quote){
        BigDecimal known=BigDecimal.ZERO,labels=BigDecimal.ZERO;boolean complete=true,labelComplete=true;
        if("CNY".equals(currency)){
            known=decimal(out.get("known_amount_cny"));labels=decimal(out.get("label_cost_cny"));
            if(labels==null)labels=BigDecimal.ZERO;
        }else{
            if(daily.isEmpty()&&(decimal(out.get("known_amount_cny"))!=null&&decimal(out.get("known_amount_cny")).signum()!=0
                ||decimal(out.get("label_cost_cny"))!=null&&decimal(out.get("label_cost_cny")).signum()!=0)){complete=false;labelComplete=false;}
            for(var row:daily){
                java.time.LocalDate date=costDate(row);
                BigDecimal product=decimal(row.get("known_amount_cny")),label=decimal(row.get("label_cost_cny"));
                BigDecimal productDisplay=product==null?null:product.signum()==0?BigDecimal.ZERO:quote==null?null:quote.fromCny(product,currency,date);
                BigDecimal labelDisplay=label==null?null:label.signum()==0?BigDecimal.ZERO:quote==null?null:quote.fromCny(label,currency,date);
                if(productDisplay==null&&product!=null)complete=false;else if(productDisplay!=null)known=known.add(productDisplay);
                if(labelDisplay==null&&label!=null)labelComplete=false;else if(labelDisplay!=null)labels=labels.add(labelDisplay);
            }
        }
        out.put("currency",currency);out.put("known_display_amount",known);
        out.put("display_amount",complete&&out.get("amount_cny")!=null?known:null);
        out.put("known_label_display_amount",labels);out.put("label_display_amount",labelComplete?labels:null);
        out.put("fx_complete",complete&&labelComplete);out.put("display_basis","人民币成本按每笔订单首次结算归属日的历史参考率换算后合计");
    }
    private static java.time.LocalDate costDate(Map<String,Object> row){
        Object value=row.containsKey("cost_fx_date")?row.get("cost_fx_date"):row.get("record_date");
        try{return value==null?null:java.time.LocalDate.parse(text(value).substring(0,10));}catch(RuntimeException invalid){return null;}
    }
    Map<String,Object> displaySummary(Scope scope,Filter filter,String kind,String currency,FinanceFx.Quote quote){
        if("CNY".equals(currency)){
            var nativeResult=summary(scope,filter,kind);displayAmounts(nativeResult,List.of(),currency,quote);return nativeResult;
        }
        String selected=scopeKind(kind,false);var q=repo.query(scope,filter,"r");
        var data=repo.readSnapshot(180,()->{
            var nativeRows=repo.aggregateWindows(filter,q,"r.record_date",1,part->
            repo.jdbc().queryForList("SELECT x.shop_id,x.settlement_date record_date,"+AGGREGATE+" FROM ("+related(selected)+part.where()+") x"
                +" LEFT JOIN finance_order_costs c ON c.order_record_id=x.order_record_id"
                +" LEFT JOIN finance_order_cost_jobs j ON j.order_record_id=x.order_record_id"
                +FinanceLabelCosts.join("x.organization_id","x.shop_id","x.reference")+" GROUP BY x.shop_id,x.settlement_date",part.args().toArray()));
            return Map.of("native",nativeRows,"corrected",FinanceFxDates.costs(repo,scope,filter,selected));
        });
        // Cost sums are not ledger monetary fields; fold their small correction relation explicitly.
        var costCorrections=new LinkedHashMap<List<Object>,Map<String,Object>>();
        for(var row:data.get("corrected")){
            var key=Arrays.<Object>asList(text(row.get("shop_id")),text(row.get("record_date")),row.get("cost_fx_date"));
            var target=costCorrections.computeIfAbsent(key,k->{
                var copy=new LinkedHashMap<String,Object>();copy.put("shop_id",row.get("shop_id"));copy.put("record_date",row.get("record_date"));copy.put("cost_fx_date",row.get("cost_fx_date"));return copy;
            });
            for(String field:COST_SUMS){var value=decimal(row.get(field));if(value!=null)target.merge(field,value,(a,b)->((BigDecimal)a).add((BigDecimal)b));}
        }
        costCorrections.values().forEach(row->row.put("amount_cny",number(row.get("pending_count"))==0?row.get("known_amount_cny"):null));
        var costFields=new ArrayList<>(COST_SUMS);costFields.add("amount_cny");
        var daily=FinanceFxDates.split(data.get("native"),new ArrayList<>(costCorrections.values()),List.of("shop_id","record_date"),costFields,"order_count","cost_fx_date");
        var byShop=new LinkedHashMap<String,Map<String,Object>>();
        for(var row:daily){
            var target=byShop.computeIfAbsent(text(row.get("shop_id")),key->new LinkedHashMap<>(Map.of("shop_id",key)));
            for(String field:COST_SUMS){var value=decimal(row.get(field));if(value!=null)target.merge(field,value,(a,b)->((BigDecimal)a).add((BigDecimal)b));}
        }
        byShop.values().forEach(row->row.put("amount_cny",number(row.get("pending_count"))==0?row.get("known_amount_cny"):null));
        var result=summary(scope,selected,new ArrayList<>(byShop.values()));
        markPriceScans(scope,filter,result);
        if("SETTLED_ORDER".equals(selected))new FinanceActualCosts(repo).attachReturns(scope,filter,result);
        displayAmounts(result,daily,currency,quote);return result;
    }
    private void markPriceScans(Scope scope,Filter filter,Map<String,Object> result){
        if(new FinanceCostPriceScans(repo).pending(scope,filter)){
            result.put("priceScanPending",true);
            result.put("productProcessing",true);
            result.put("processing",true);
        }
    }
    private List<Map<String,Object>> summarizeRelation(String relation,FinanceRepository.Query q,boolean review){
        return summarizeRelation(relation,q,review,false);
    }

    private List<Map<String,Object>> summarizeRelation(String relation,FinanceRepository.Query q,boolean review,boolean separated){
        return repo.jdbc().queryForList("SELECT x.shop_id,"+(review?REVIEW_AGGREGATE:AGGREGATE)+" FROM ("+relation+q.where()+") x"
            +" LEFT JOIN finance_order_costs c ON c.order_record_id=x.order_record_id"
            +FinancePublishedCosts.jobJoin("x.order_record_id",separated)
            +FinanceLabelCosts.join("x.organization_id","x.shop_id","x.reference")+" GROUP BY x.shop_id",q.args().toArray());
    }
    // Each variant repeats the same DISTINCT as the original settlement scope.
    List<Map<String,Object>> settlementDayFacts(Scope scope,Filter filter){
        boolean separated=repo.costProgressMode(scope).separated();
        return repo.aggregateSettlementRecords(scope,filter,(source,part)->repo.jdbc().queryForList("""
            SELECT x.shop_id,x.record_date,x.filter_currency,
            """+AGGREGATE+"""
            FROM (
                SELECT DISTINCT o.id order_record_id,r.organization_id,r.shop_id,r.order_id reference,r.record_date,
                    CASE WHEN variants.by_currency=1 THEN r.currency ELSE '' END filter_currency
                FROM %s
                LEFT JOIN finance_records o FORCE INDEX(idx_finance_settled_order)
                  ON o.organization_id=r.organization_id AND o.shop_id=r.shop_id
                  AND o.kind='ORDER' AND o.source='API' AND o.order_id=r.order_id
                CROSS JOIN (SELECT 0 by_currency UNION ALL SELECT 1) variants
                WHERE (variants.by_currency=0 OR r.currency<>'') AND
                """.formatted(source)+firstSettlement("r",false)+" AND "+part.where()+"""
            ) x LEFT JOIN finance_order_costs c ON c.order_record_id=x.order_record_id
            """+FinancePublishedCosts.jobJoin("x.order_record_id",separated)+FinanceLabelCosts.join("x.organization_id","x.shop_id","x.reference")
                +" GROUP BY x.shop_id,x.record_date,x.filter_currency",part.args().toArray()));
    }

    List<Map<String,Object>> nativeSettlementRows(Scope scope,Filter filter){
        boolean separated=repo.costProgressMode(scope).separated();
        return repo.aggregateSettlementRecords(scope,filter,
            (source,part)->summarizeRelation(related("SETTLEMENT",source),part,false,separated));
    }

    Map<String,Object> settlementSummaryFromDays(Scope scope,List<Map<String,Object>> chunks){
        return summarizeDays(scope,"SETTLEMENT",chunks,repo.costProgressMode(scope).separated());
    }

    private Map<String,Object> summary(Scope scope,Filter filter,String selected,FinanceRepository.Query q,boolean review){
        return summary(scope,filter,selected,q,review,false);
    }

    private Map<String,Object> summary(Scope scope,Filter filter,String selected,FinanceRepository.Query q,boolean review,boolean separated){
        String relation=related(selected);
        // These relations assign each deduplicated order to one first-settlement day.
        // Refund occurrences and explicit bills retain their whole-range DISTINCT.
        if(!Set.of("SETTLED_ORDER","SAMPLE_SETTLED","REFUND_SETTLED","SETTLEMENT").contains(selected))
            return summary(scope,selected,summarizeRelation(relation,q,review,separated),separated);
        return repo.readSnapshot(180,()->{
            var chunks=repo.aggregateWindows(filter,q,"r.record_date",1,part->summarizeRelation(relation,part,review,separated));
            return summarizeDays(scope,selected,chunks,separated);
        });
    }
    private Map<String,Object> summarizeDays(Scope scope,String selected,List<Map<String,Object>> chunks,boolean separated){
        var byShop=new LinkedHashMap<String,Map<String,Object>>();
        for(var row:chunks){
            var shop=byShop.computeIfAbsent(text(row.get("shop_id")),id->new LinkedHashMap<>(Map.of("shop_id",id)));
            for(String field:SCOPED_COST_SUMS){var value=decimal(row.get(field));if(value!=null)shop.merge(field,value,(a,b)->((BigDecimal)a).add((BigDecimal)b));else shop.putIfAbsent(field,null);}
            var amount=decimal(row.get("amount_cny"));if(amount!=null)shop.merge("amount_cny",amount,(a,b)->((BigDecimal)a).add((BigDecimal)b));
        }
        byShop.values().forEach(row->{if(number(row.get("pending_count"))>0)row.put("amount_cny",null);});
        return summary(scope,selected,new ArrayList<>(byShop.values()),separated);
    }
    private Map<String,Object> summary(Scope scope,String selected,List<Map<String,Object>> perShop){
        return summary(scope,selected,perShop,false);
    }
    private Map<String,Object> summary(Scope scope,String selected,List<Map<String,Object>> perShop,boolean separated){
        var total=new LinkedHashMap<String,Object>();
        for(String key:COST_SUMS){
            BigDecimal n=BigDecimal.ZERO;for(var row:perShop){BigDecimal v=decimal(row.get(key));if(v!=null)n=n.add(v);}total.put(key,n);
        }
        long reviews=perShop.stream().mapToLong(row->number(row.get("price_review_count"))).sum();
        if(reviews>0){
            var known=perShop.stream().map(row->decimal(row.get("price_review_known_amount_cny")))
                .filter(Objects::nonNull).reduce(BigDecimal.ZERO,BigDecimal::add);
            total.put("price_review_count",reviews);
            total.put("price_review_known_amount_cny",known);
        }
        total.put("amount_cny",number(total.get("pending_count"))==0?total.get("known_amount_cny"):null);
        var result=new LinkedHashMap<String,Object>();result.put("total",total);result.put("shops",perShop);result.put("currency","CNY");
        result.put("scope",selected);result.put("basis",switch(selected){
            case "SETTLED_ORDER"->"仅统计非刷单的平台已结算订单，按首次平台结算日期归属，每笔订单商品成本只计一次；待结算订单不计入。";
            case "SAMPLE_SETTLED"->"已结算样品订单的商品成本，已包含在商品成本合计中，不重复加计；以平台样品标记为准，不将零金额订单直接认定为样品。";
            case "REFUND","REFUND_SETTLED"->"按首次平台结算日期核对关联退款的已结算订单成本，同一订单去重；不重复扣减或自动退回商品成本。";
            case "PENDING"->"待结算订单尚未完成平台结算，不计入已结算商品成本。";
            case "SETTLEMENT"->"所选结算日期内首次结算的订单成本；后续重复结算或调整不重复计整单成本。";
            case "BILL","RECONCILIATION"->"仅计入归属于所选账单的首次平台结算订单成本；重复结算或调整不重复计整单成本。";
            default->"仅核对已完成平台结算的订单商品成本；未结算订单不计入。";
        });
        result.put("formula","有实际出库凭据时使用 ERP 型号、数量及人民币成本；其余先用商品 SKU、再用平台 SKU 匹配型号，按单价 × 购买数量 × 组合数量计算。");
        result.put("pendingNote","成本待补齐或零单价待核对时，完整成本待确认；历史月份价格标为估算。");
        boolean productRebuilding=false,labelRebuilding=false;
        if(!separated&&!perShop.isEmpty()){
            String slots=String.join(",",Collections.nCopies(perShop.size(),"?"));var args=new ArrayList<Object>();args.add(scope.organizationId());perShop.forEach(row->args.add(row.get("shop_id")));
            for(var rebuild:repo.jdbc().queryForList("SELECT DISTINCT status FROM finance_cost_rebuilds WHERE organization_id=? AND status IN ('READY','LABELS') AND shop_id IN ("+slots+")",args.toArray())){
                if("READY".equals(rebuild.get("status")))productRebuilding=true;
                else labelRebuilding=true;
            }
            if(!productRebuilding)productRebuilding=FinanceCostTargetScans.pending(repo,scope,perShop.stream().map(row->row.get("shop_id")).toList());
        }
        boolean productProcessing=productRebuilding||number(total.get("product_queued_count"))>0;
        boolean labelProcessing=false; // Invoice generations publish atomically, independently of SKU rebuild jobs.
        result.put("productProcessing",productProcessing);result.put("labelProcessing",labelProcessing);
        result.put("rebuilding",productRebuilding);result.put("processing",productProcessing);
        return result;
    }
    /** Drill down using the source's date basis; a selected bill is not restricted to order creation dates. */
    public Map<String,Object> orders(Scope scope,Filter filter,String kind,String recordId,int page){
        return orders(scope,filter,kind,recordId,page,"ALL");
    }
    public Map<String,Object> orders(Scope scope,Filter filter,String kind,String recordId,int page,String status){return orders(scope,filter,kind,recordId,page,status,"");}
    public Map<String,Object> orders(Scope scope,Filter filter,String kind,String recordId,int page,String status,String numbers){
        String selectedStatus=costStatus(status);
        String selected=scopeKind(kind,!text(recordId).isBlank());
        if(!Set.of("SETTLED_ORDER","SAMPLE_SETTLED","ORDER","REFUND","REFUND_SETTLED","SETTLEMENT","PENDING","BILL","RECONCILIATION").contains(selected))throw bad("成本来源类型不正确");
        FinanceRepository.Query q=text(recordId).isBlank()?repo.query(scope,filter,"r"):
                new FinanceRepository.Query("r.organization_id=? AND r.id=? AND "+FinanceRepository.visible("r"),List.of(scope.organizationId(),recordId));
        q=FinanceRecordSearch.orders(q,Set.of("BILL","RECONCILIATION").contains(selected)?"o.order_id":"r.order_id",numbers);
        String from=" FROM ("+related(selected)+q.where()+") x";
        // The exact same deduplicated relation supplies the summary and page count.
        var costs=text(recordId).isBlank()?summary(scope,filter,selected,q,true)
            :summary(scope,selected,summarizeRelation(related(selected),q,true));
        markPriceScans(scope,filter,costs);
        if(text(recordId).isBlank()&&"SETTLED_ORDER".equals(selected)&&FinanceRecordSearch.numbers(numbers).isEmpty())
            new FinanceActualCosts(repo).attachReturns(scope,filter,costs);
        var amountSummary=selectedAmountSummary(map(costs.get("total")),selectedStatus);
        long total=number(amountSummary.get("order_count"));
        int safePage=Math.max(1,page);var args=new ArrayList<>(q.args());args.add(50);args.add((safePage-1L)*50);
        var items=repo.jdbc().queryForList("""
            SELECT o.id,x.shop_id,o.platform,'ORDER' kind,o.external_id,COALESCE(o.order_id,x.reference) order_id,
              o.status,o.record_date,o.currency,o.amount,o.source,o.updated_at,o.raw_json,
            """+(Set.of("SETTLED_ORDER","SAMPLE_SETTLED","REFUND_SETTLED").contains(selected)?"x.settlement_date":"NULL")+" first_settlement_date"
                +from+" LEFT JOIN finance_records o ON o.id=x.order_record_id"+costStatusWhere(selectedStatus)
                +" ORDER BY "+(Set.of("SETTLED_ORDER","SAMPLE_SETTLED","REFUND_SETTLED").contains(selected)?"x.settlement_date":"o.record_date")+" DESC,x.order_record_id,x.shop_id,x.reference LIMIT ? OFFSET ?",args.toArray());
        items.forEach(repo::enrich);attach(scope,items,false);attachSettlementAmounts(scope,items);
        for(var item:items)if(item.get("id")==null){item.put("product_cost_state","订单待同步");item.put("product_cost_pending",1);}
        pendingIssues(scope,items);
        var result=new LinkedHashMap<String,Object>();
        result.put("items",items);result.put("total",total);result.put("page",safePage);result.put("pageSize",50);
        if(text(recordId).isBlank()){
            var months=new FinanceReportingMonths(repo).coverage(scope,filter);
            if(!months.isEmpty()){result.put("reportingMonths",months);result.put("reportingMonthNotice",FinanceReportingMonths.NOTE);}
        }
        result.put("costStatus",selectedStatus);
        result.put("costAmountSummary",amountSummary);
        result.put("productCosts",costs);return result;
    }
    Map<String,Object> pendingMatchGaps(Scope scope,Filter filter,String kind,String recordId,String numbers){
        String selected=scopeKind(kind,!text(recordId).isBlank());
        if(!Set.of("SETTLED_ORDER","SAMPLE_SETTLED","ORDER","REFUND","REFUND_SETTLED","SETTLEMENT","PENDING","BILL","RECONCILIATION").contains(selected))
            throw bad("成本来源类型不正确");
        return repo.readSnapshot(30,()->{
            var members=text(recordId).isBlank()&&"SETTLED_ORDER".equals(selected)&&FinanceRecordSearch.numbers(numbers).isEmpty()
                ?repo.dashboardSettledMembers(scope,filter):Optional.<FinanceRepository.Query>empty();
            var q=members.orElseGet(()->{
                var filters=text(recordId).isBlank()?repo.query(scope,filter,"r"):
                    new FinanceRepository.Query("r.organization_id=? AND r.id=? AND "+FinanceRepository.visible("r"),List.of(scope.organizationId(),recordId));
                filters=FinanceRecordSearch.orders(filters,Set.of("BILL","RECONCILIATION").contains(selected)?"o.order_id":"r.order_id",numbers);
                return new FinanceRepository.Query(related(selected)+filters.where(),filters.args());
            });
            // Materialize each order's flags before grouping so MySQL does not reuse lateral values across orders.
            var grouped=repo.jdbc().queryForList("""
                SELECT /*+ NO_MERGE(grouped) */ gap,COUNT(*) orders FROM (
                  SELECT CASE
                    WHEN j.order_record_id IS NOT NULL THEN 'QUEUED'
                    WHEN x.order_record_id IS NULL THEN 'MISSING_ORDER'
                    WHEN c.order_record_id IS NULL THEN 'NO_RESULT'
                    WHEN evidence.missing_price AND evidence.no_match THEN 'MIXED'
                    WHEN evidence.missing_price THEN 'MATCHED_NO_PRICE'
                    WHEN evidence.no_match THEN 'NO_MATCH'
                    WHEN evidence.missing_warehouse THEN 'MISSING_WAREHOUSE'
                    WHEN NOT COALESCE(evidence.has_issue,0) THEN 'UNRECORDED_REASON'
                    ELSE 'OTHER'
                  END gap FROM (
                """+q.where()+"""
                  ) x
                  LEFT JOIN finance_order_costs c ON c.order_record_id=x.order_record_id AND c.organization_id=x.organization_id
                  LEFT JOIN finance_order_cost_jobs j ON j.order_record_id=x.order_record_id AND j.organization_id=x.organization_id AND j.priority<2
                  LEFT JOIN LATERAL (
                    SELECT MAX(item.issue LIKE '缺少 % 可用成本价' AND item.code<>'') missing_price,
                      MAX(item.issue LIKE '%SKU%未匹配到%' OR item.issue LIKE '%未匹配到唯一成本型号%') no_match,
                      MAX(item.issue LIKE '%请配置成本仓%' OR item.issue LIKE '%无法唯一匹配店铺国家%') missing_warehouse,
                      MAX(item.issue<>'') has_issue
                    FROM JSON_TABLE(IF(c.status='INCOMPLETE',c.data_json,JSON_OBJECT()),'$.lines[*]'
                      COLUMNS(issue VARCHAR(768) PATH '$.issue',code VARCHAR(512) PATH '$.costCode')) item
                  ) evidence ON TRUE
                  WHERE j.order_record_id IS NOT NULL OR c.order_record_id IS NULL OR
                    (c.status NOT IN ('READY','ESTIMATED','EXCLUDED') AND
                """+zeroPriceReview("c")+"""
                   =0)
                ) grouped GROUP BY gap
                """,q.args().toArray());
            return Map.of("counts",grouped);
        });
    }

    static Map<String,Object> selectedAmountSummary(Map<String,Object> totals,String selectedStatus){
        String selected=costStatus(selectedStatus);
        var summary=new LinkedHashMap<String,Object>();
        long review=number(totals.get("price_review_count")),missing=number(totals.get("pending_count"))-review;
        BigDecimal reviewKnown=Objects.requireNonNullElse(decimal(totals.get("price_review_known_amount_cny")),BigDecimal.ZERO);
        BigDecimal known=Objects.requireNonNullElse(decimal(totals.get("known_amount_cny")),BigDecimal.ZERO);
        long count=number(totals.get("order_count"));
        if(selected.equals("PENDING")){
            count=missing;review=0;
            known=Objects.requireNonNullElse(decimal(totals.get("pending_known_amount_cny")),BigDecimal.ZERO).subtract(reviewKnown);
        }else if(selected.equals(PRICE_REVIEW)){
            count=review;missing=0;known=reviewKnown;
        }
        summary.put("currency","CNY");summary.put("order_count",count);
        summary.put("pending_count",missing);summary.put("price_review_count",review);
        summary.put("known_amount_cny",known);summary.put("amount_cny",missing+review==0?known:null);
        return summary;
    }
    /** Shared page/export amounts: use the first settlement day's provider fields, never buyer payment. */
    void attachSettlementAmounts(Scope scope,List<Map<String,Object>> items){
        for(int start=0;start<items.size();start+=100){
            var batch=items.subList(start,Math.min(start+100,items.size()));
            var keys=new LinkedHashSet<List<String>>();
            for(var row:batch){
                String order=first(row,"order_id","reference");
                if(!order.isBlank())keys.add(List.of(text(row.get("shop_id")),order));
            }
            if(keys.isEmpty())continue;
            // Probe each complete indexed identity. SQL DISTINCT matches the ledger collation.
            var values=repo.jdbc().queryForList("""
                SELECT s.shop_id,s.order_id,s.currency settlement_currency,MIN(s.record_date) first_settlement_date,
                  MAX(JSON_UNQUOTE(JSON_EXTRACT(s.raw_json,'$._finance_reporting_month'))) reporting_month,
                  MAX(JSON_UNQUOTE(JSON_EXTRACT(s.raw_json,'$._finance_original_settlement_date'))) platform_settlement_date,
                  COUNT(*) settlement_records,COUNT(s.revenue) known_goods,COUNT(s.amount) known_net,
                  SUM(s.revenue) settlement_goods_amount,SUM(s.amount) settlement_net_amount
                FROM (SELECT DISTINCT requested.shop_key,requested.order_key
                      FROM JSON_TABLE(CAST(? AS JSON),'$[*]' COLUMNS(
                        shop_key VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci PATH '$[0]',
                        order_key VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci PATH '$[1]'
                      )) requested) keys_for_report
                STRAIGHT_JOIN finance_records s FORCE INDEX(idx_finance_cost_order)
                  ON s.organization_id=? AND s.shop_id=keys_for_report.shop_key
                 AND s.order_id=keys_for_report.order_key AND s.kind='SETTLEMENT'
                WHERE
                """+firstSettlement("s",false)+" AND "+FinanceRepository.visible("s")
                +" GROUP BY s.shop_id,s.order_id,s.currency",repo.write(keys),scope.organizationId());
            var grouped=new HashMap<String,List<Map<String,Object>>>();
            for(var row:values)grouped.computeIfAbsent(text(row.get("shop_id"))+"\0"+text(row.get("order_id")),key->new ArrayList<>()).add(row);
            for(var row:batch){
                var matches=grouped.getOrDefault(text(row.get("shop_id"))+"\0"+first(row,"order_id","reference"),List.of());
                row.put("settlement_goods_amount",null);row.put("settlement_net_amount",null);row.put("settlement_currency","");
                row.put("settlement_amount_note","销售收入待补齐，不以原订单金额或净结算替代");
                if(matches.size()!=1){if(matches.size()>1)row.put("settlement_amount_note","订单存在不同结算币种，请在结算明细分币种核对");continue;}
                var value=matches.getFirst();row.put("settlement_currency",value.get("settlement_currency"));
                row.put("first_settlement_date",value.get("first_settlement_date"));
                if(value.get("reporting_month")!=null){
                    row.put("reporting_month",value.get("reporting_month"));
                    row.put("platform_settlement_date",value.get("platform_settlement_date"));
                    row.put("reporting_date_source",FinanceReportingMonths.SOURCE);
                }
                if(number(value.get("known_goods"))==number(value.get("settlement_records"))){
                    row.put("settlement_goods_amount",value.get("settlement_goods_amount"));
                    row.put("settlement_amount_note","首次结算账单日期的销售收入，商家优惠和退款已体现在收入中；后续调整请查结算明细");
                }
                if(number(value.get("known_net"))==number(value.get("settlement_records")))row.put("settlement_net_amount",value.get("settlement_net_amount"));
            }
        }
    }
    private void pendingIssues(Scope scope,List<Map<String,Object>> items){
        var pending=new LinkedHashMap<String,Map<String,Object>>();
        for(var row:items)if(number(row.get("product_cost_pending"))+number(row.get("product_cost_price_review"))>0){
            row.put("product_cost_issue",row.get("id")==null?"关联订单尚未同步":"等待后台计算成本");
            if(row.get("id")!=null)pending.put(text(row.get("id")),row);
        }
        if(pending.isEmpty())return;
        var args=new ArrayList<Object>();args.add(scope.organizationId());args.addAll(pending.keySet());
        String slots=String.join(",",Collections.nCopies(pending.size(),"?"));
        for(var snapshot:repo.jdbc().queryForList("""
            SELECT c.order_record_id,c.data_json,r.status rebuild_status FROM finance_order_costs c
            LEFT JOIN finance_order_cost_jobs j ON j.order_record_id=c.order_record_id
            LEFT JOIN finance_cost_rebuilds r ON r.organization_id=c.organization_id AND r.shop_id=c.shop_id
            WHERE c.organization_id=? AND c.order_record_id IN (%s) AND (j.order_record_id IS NULL OR j.priority=2)
            """.formatted(slots),args.toArray())){
            var cost=new FinanceOrderCosts(repo).decode(snapshot.get("data_json"));var issues=new LinkedHashSet<String>();
            if("READY".equals(snapshot.get("rebuild_status"))&&!FinanceOrderCosts.POLICY_VERSION.equals(cost.get("policyVersion"))){
                pending.get(text(snapshot.get("order_record_id"))).put("product_cost_issue","匹配规则已更新，后台正在按商品 SKU、平台 SKU 重新计算成本");
                continue;
            }
            for(var line:rows(cost.get("lines")))if(!text(line.get("issue")).isBlank())issues.add(text(line.get("issue")));
            if(!issues.isEmpty())pending.get(text(snapshot.get("order_record_id"))).put("product_cost_issue",String.join("；",issues));
        }
    }
    public void attach(Scope scope,List<Map<String,Object>> records,boolean detail){
        new FinanceOrderCharges(repo).attach(scope,records);
        var eligible=records.stream().filter(r->Set.of("ORDER","REFUND","SETTLEMENT","BILL","PENDING").contains(text(r.get("kind")))).toList();
        if(eligible.isEmpty())return;
        // Bound each enrichment query, including full exports.
        for(int from=0;from<eligible.size();from+=100){
            var page=eligible.subList(from,Math.min(from+100,eligible.size()));
            String slots=String.join(",",Collections.nCopies(page.size(),"?"));var args=new ArrayList<Object>();args.add(scope.organizationId());page.forEach(r->args.add(r.get("id")));
            String sql="""
                SELECT x.record_id,%s FROM (
                  SELECT DISTINCT r.id record_id,r.organization_id,r.shop_id,o.id order_record_id,
                    COALESCE(NULLIF(o.order_id,''),NULLIF(t.order_id,''),NULLIF(r.order_id,''),r.external_id) reference
                  FROM finance_records r FORCE INDEX(PRIMARY)
                  LEFT JOIN finance_records t FORCE INDEX(idx_finance_cost_statement)
                    ON r.kind='BILL' AND t.organization_id=r.organization_id AND t.shop_id=r.shop_id
                    AND t.kind='SETTLEMENT' AND t.source='API' AND t.statement_id=r.external_id
                  LEFT JOIN finance_records o FORCE INDEX(idx_finance_settled_order) ON o.organization_id=r.organization_id AND o.shop_id=r.shop_id
                    AND o.kind='ORDER' AND o.source='API'
                    AND o.order_id=CASE WHEN r.kind='BILL' THEN t.order_id ELSE r.order_id END
                  WHERE r.organization_id=? AND r.id IN (%s) AND (%s)
                ) x LEFT JOIN finance_order_costs c ON c.order_record_id=x.order_record_id
                  LEFT JOIN finance_order_cost_jobs j ON j.order_record_id=x.order_record_id
                %s
                GROUP BY x.record_id
                """.formatted(REVIEW_AGGREGATE,slots,
                    "(r.kind IN ('ORDER','REFUND') AND "+hasSettlement("r","r.order_id")+" AND "+FinanceOrderCharges.normalOrder("r")+")"
                    +" OR (r.kind='SETTLEMENT' AND "+firstSettlement("r",true)+")"
                    +" OR (r.kind='BILL' AND "+firstSettlement("t",true)+")",
                    FinanceLabelCosts.join("x.organization_id","x.shop_id","x.reference"));
            var values=new HashMap<String,Map<String,Object>>();
            for(var row:repo.jdbc().queryForList(sql,args.toArray()))values.put(text(row.get("record_id")),row);
            for(var row:page){
                var costs=values.get(text(row.get("id")));
                if(costs==null){
                    row.put("product_cost_cny",null);row.put("product_cost_known_cny",null);row.put("product_cost_pending",0);
                    row.put("product_cost_state",Boolean.TRUE.equals(row.get("marketing_order"))?"刷单，不计经营成本":Set.of("BILL","SETTLEMENT").contains(text(row.get("kind")))?"本条未新增商品成本":"未结算，不计入");
                    row.put("product_cost_note","仅首次平台结算计入商品成本；未结算订单与后续重复结算不重复计入。");
                    row.put("label_cost_cny",null);
                    row.put("label_cost_note",Boolean.TRUE.equals(row.get("marketing_order"))?"刷单不计入经营贴单成本":"本条未新增贴单成本；仅首次结算计入");
                    continue;
                }
                row.put("product_cost_cny",costs.get("amount_cny"));row.put("product_cost_known_cny",costs.get("known_amount_cny"));
                long review=number(costs.get("price_review_count")),missing=number(costs.get("pending_count"))-review;
                row.put("product_cost_pending",missing);row.put("product_cost_price_review",review);
                row.put("product_cost_basis",number(costs.get("actual_count"))>0
                    ?number(costs.get("actual_count"))==number(costs.get("ready_count"))?"实际出库成本":"实际出库与标准成本"
                    :"标准成本");
                row.put("product_cost_state",missing>0?"待补齐":review>0?FinanceOrderCosts.ZERO_PRICE_REVIEW:number(costs.get("excluded_count"))==number(costs.get("order_count"))?"不计成本":number(costs.get("estimated_count"))>0?"历史价估算":"已计算");
                row.put("product_cost_note","已结算订单商品成本（人民币）；首次结算计入，退款只作关联核对，不再重复扣减。");
                row.put("label_cost_cny",number(costs.get("label_matched_count"))==0||number(costs.get("label_missing_count"))>0||number(costs.get("charges_pending"))>0?null:costs.get("label_cost_cny"));
                row.put("label_cost_note",number(costs.get("charges_pending"))>0?"账单费用冲突，待核对":number(costs.get("label_missing_count"))>0?"贴单账单待补齐":"仓库账单实际操作费，人民币；已去重");
                if(detail&&"ORDER".equals(row.get("kind"))&&(number(costs.get("queued_count"))==0||number(costs.get("pending_count"))==0)){
                    var snapshots=repo.jdbc().queryForList("SELECT data_json,version,updated_at FROM finance_order_costs WHERE organization_id=? AND order_record_id=?",scope.organizationId(),row.get("id"));
                    if(!snapshots.isEmpty()){
                        var snapshot=new FinanceOrderCosts(repo).decode(snapshots.getFirst().get("data_json"));
                        snapshot=new LinkedHashMap<>(snapshot);
                        if(review>0&&missing==0)snapshot.put("note",FinanceOrderCosts.ZERO_PRICE_NOTE);
                        snapshot.remove("labelRuleId");snapshot.remove("labelRuleVersion");
                        snapshot.put("labelCostCny",row.get("label_cost_cny"));snapshot.put("labelNote",row.get("label_cost_note"));
                        snapshot.put("labelBasis","WAREHOUSE_INVOICE");
                        row.put("productCost",snapshot);row.put("product_cost_version",snapshots.getFirst().get("version"));
                    }
                }
            }
        }
    }
}
