package com.yingdao.aicommerce.finance;

import com.yingdao.aicommerce.ops.MaintenanceGate;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.sql.Date;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static com.yingdao.aicommerce.finance.FinanceData.*;

@Component
final class FinanceLabelReconciliation {
    private static final String INVOICE_GAP = "r.match_checked=TRUE AND r.match_status='UNMATCHED' AND r.matched_shop_id IS NULL";
    private static final String ORDER_GAP = """
        AND EXISTS (SELECT 1 FROM finance_records o FORCE INDEX(idx_finance_settled_order)
          WHERE o.organization_id=r.organization_id AND o.shop_id=r.shop_id AND o.kind='ORDER'
            AND o.order_id=r.order_id AND o.source='API')
        AND NOT EXISTS (
          SELECT 1 FROM finance_label_invoice_rows x FORCE INDEX(idx_label_invoice_shop)
          STRAIGHT_JOIN finance_label_imports i ON i.id=x.import_id AND i.organization_id=x.organization_id
          WHERE x.organization_id=r.organization_id AND x.matched_shop_id=r.shop_id AND x.order_id=r.order_id
            AND x.match_status='MATCHED' AND i.status IN ('READY','REMOVE_QUEUED'))
        """;
    private static final String SETTLED_SOURCE = """
        FROM finance_records r FORCE INDEX(idx_finance_company_kind_date)
        JOIN finance_connections c ON c.organization_id=r.organization_id AND c.id=r.shop_id AND c.status<>'REMOVED'
        WHERE
        """;
    private static final int CACHE_SIZE=32;
    private static final int PAGE_SIZE=50;
    private static final long LEDGER_REFRESH_SECONDS=60;
    private static final long RETRY_SECONDS=30;
    private final FinanceRepository repo;
    private final FinanceReadCache readCache;
    private final ThreadPoolExecutor executor=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(2),
            task->{var thread=new Thread(task,"finance-label-reconciliation");thread.setDaemon(true);return thread;});
    private final LinkedHashMap<Selection,Summary> summaries=new LinkedHashMap<>(8,.75f,true);

    private record Selection(Scope scope,Filter filter){}
    private record Revision(long label,String ledger){}
    private static final class Summary {
        boolean running,failed;
        Instant attempted=Instant.EPOCH, confirmed;
        Revision revision;
        Map<String,Object> amounts=Map.of();
    }

    FinanceLabelReconciliation(FinanceRepository repo,FinanceReadCache readCache){
        this.repo=repo;
        this.readCache=readCache;
    }

    @PreDestroy void stop(){executor.shutdownNow();}

    Map<String,Object> summary(Scope scope,Filter filter,Map<String,Object> labelState,boolean processing){
        var selection=new Selection(scope,filter);
        var requested=new Revision(number(labelState.get("applied_revision")),ledgerRevision(scope));
        var now=Instant.now();
        synchronized(summaries){
            var result=summaries.get(selection);
            if(result==null){
                if(summaries.size()>=CACHE_SIZE){
                    var oldest=summaries.values().iterator();
                    while(oldest.hasNext()){
                        if(!oldest.next().running){oldest.remove();break;}
                    }
                }
                result=new Summary();
                summaries.put(selection,result);
            }
            boolean changed=result.revision==null||result.revision.label()!=requested.label()
                    ||now.isAfter(result.attempted.plusSeconds(LEDGER_REFRESH_SECONDS))
                        &&(requested.ledger()==null||!requested.ledger().equals(result.revision.ledger()));
            if(!processing&&changed&&!result.running
                    &&(!result.failed||now.isAfter(result.attempted.plusSeconds(RETRY_SECONDS)))){
                submit(selection,result,requested,now);
            }
            var response=new LinkedHashMap<>(result.amounts);
            response.put("status",processing||result.running?"UPDATING":result.failed?"RETRYING":result.confirmed==null?"WAITING":"READY");
            if(result.confirmed!=null)response.put("confirmedAt",result.confirmed.toString());
            return response;
        }
    }

    private String ledgerRevision(Scope scope){
        if(readCache==null)return null;
        try{return readCache.labelReconciliationRevision(scope);}
        catch(RuntimeException unavailable){return null;}
    }

    private void submit(Selection selection,Summary result,Revision requested,Instant now){
        result.running=true;
        result.attempted=now;
        try{
            executor.execute(()->{
                try{
                    MaintenanceGate.runIfOpen(()->{
                        var amounts=repo.readSnapshot(60,()->calculate(selection.scope(),selection.filter(),requested.label()));
                        if(amounts.isEmpty())return;
                        synchronized(summaries){
                            result.revision=requested;
                            result.confirmed=Instant.now();
                            result.amounts=amounts;
                            result.failed=false;
                        }
                    });
                }catch(RuntimeException failure){
                    org.slf4j.LoggerFactory.getLogger(getClass()).warn("Label reconciliation summary will retry: {}",failure.getClass().getSimpleName());
                    synchronized(summaries){result.failed=true;}
                }finally{
                    synchronized(summaries){result.running=false;}
                }
            });
        }catch(RejectedExecutionException busy){
            result.running=false;
        }
    }

    Map<String,Object> calculate(Scope scope,Filter filter,long appliedRevision){
        long current=number(repo.jdbc().queryForObject("""
            SELECT COALESCE(MAX(IF(requested_revision=applied_revision,applied_revision,-1)),0)
            FROM finance_label_state WHERE organization_id=?
            """,Long.class,scope.organizationId()));
        if(current!=appliedRevision)return Map.of();
        var invoice=repo.jdbc().queryForMap("""
            SELECT COUNT(*) invoiceRows, COALESCE(SUM(r.order_id=''),0) emptyReferences
            FROM finance_label_imports i STRAIGHT_JOIN finance_label_invoice_rows r ON r.import_id=i.id
            WHERE i.organization_id=? AND i.status='READY'
              AND (i.period_start IS NULL OR i.period_start<=?) AND (i.period_end IS NULL OR i.period_end>=?)
              AND r.transaction_date BETWEEN ? AND ? AND
            """+INVOICE_GAP,scope.organizationId(),Date.valueOf(filter.end()),Date.valueOf(filter.start()),
                Date.valueOf(filter.start()),Date.valueOf(filter.end()));
        var missingByPlatform=new TreeMap<String,Long>();
        // Small consecutive date windows keep each read's working set bounded.
        for(var start=filter.start();!start.isAfter(filter.end());start=start.plusDays(3)){
            var last=start.plusDays(2);
            var window=new Filter(start,last.isAfter(filter.end())?filter.end():last,filter.shopId(),filter.platform(),
                    filter.currency(),filter.granularity(),filter.groupId());
            var match=orders(scope,window,"");
            var missing=repo.jdbc().queryForList("SELECT r.platform,COUNT(*) orders "+SETTLED_SOURCE+match.where()+" GROUP BY r.platform",
                    match.args().toArray());
            for(var row:missing)missingByPlatform.merge(text(row.get("platform")),number(row.get("orders")),Long::sum);
        }
        return Map.of("invoiceRows",number(invoice.get("invoiceRows")),"emptyReferences",number(invoice.get("emptyReferences")),
                "orderRows",missingByPlatform.values().stream().mapToLong(Long::longValue).sum(),"orderPlatforms",missingByPlatform);
    }

    Map<String,Object> orderPage(Scope scope,Filter filter,String numbers,int page){
        return repo.readSnapshot(20,()->{
            var match=orders(scope,filter,numbers);
            var args=new ArrayList<>(match.args());
            args.add(PAGE_SIZE+1);
            args.add((page-1L)*PAGE_SIZE);
            var rows=repo.jdbc().queryForList("""
                SELECT r.id,r.order_id,r.record_date first_settlement_date,r.platform,r.shop_id,
                  COALESCE(NULLIF(c.display_name,''),c.name) shop_name
                """+SETTLED_SOURCE+match.where()+" ORDER BY r.record_date DESC,r.id LIMIT ? OFFSET ?",args.toArray());
            return Map.of("rows",rows.stream().limit(PAGE_SIZE).toList(),"page",page,"hasMore",rows.size()>PAGE_SIZE);
        });
    }

    static FinanceRepository.Query invoiceRows(Filter filter,FinanceRepository.Query query){
        var args=new ArrayList<>(query.args());
        args.add(Date.valueOf(filter.start()));
        args.add(Date.valueOf(filter.end()));
        return new FinanceRepository.Query(query.where()+" AND "+INVOICE_GAP+" AND r.transaction_date BETWEEN ? AND ?",args);
    }

    private FinanceRepository.Query orders(Scope scope,Filter filter,String numbers){
        var scopeQuery=repo.exportRateScope(scope,filter,true,true);
        return FinanceRecordSearch.orders(new FinanceRepository.Query(
                scopeQuery.where()+" AND "+FinanceCostReport.firstSettlement("r",true)+ORDER_GAP,scopeQuery.args()),
                "r.order_id",numbers);
    }
}
