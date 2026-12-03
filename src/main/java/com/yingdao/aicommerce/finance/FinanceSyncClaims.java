package com.yingdao.aicommerce.finance;

import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.concurrent.*;
import static com.yingdao.aicommerce.finance.FinanceData.*;

/** Short database transactions serialize claims for one shop across all application instances. */
final class FinanceSyncClaims {
    record Claim(Map<String,Object> row,String token,Semaphore permit) implements AutoCloseable {
        @Override public void close(){permit.release();}
    }
    private final FinanceRepository repo;
    private final Map<String,Semaphore> platforms=new ConcurrentHashMap<>();
    FinanceSyncClaims(FinanceRepository repo){this.repo=repo;}
    Claim claim(){return claim(true);}
    Claim claim(boolean historyAllowed){
        var db=repo.jdbc();
        var due=db.queryForList("""
            WITH eligible AS (
            SELECT st.organization_id,st.user_id,st.shop_id,st.channel,f.platform,
              CASE WHEN st.channel='ORDER_REPAIR' OR
                (st.channel='SHOPEE_WALLET' AND JSON_EXTRACT(st.checkpoint_json,'$.backfill')=TRUE)
                THEN 1 ELSE %s END history_rank,
              CASE WHEN st.channel='SHOPEE_WALLET'
                       AND st.priority_requested_at>=UTC_TIMESTAMP(6)-INTERVAL 30 MINUTE
                   THEN 0 ELSE 1 END wallet_priority,
              st.priority_requested_at,
              CASE WHEN JSON_EXTRACT(st.checkpoint_json,'$.missingSettlementPass')=TRUE THEN 0 ELSE 1 END recovery_rank,
              TIMESTAMPADD(SECOND,CASE WHEN st.channel='ORDER_LIVE' THEN -30 ELSE 0 END,st.next_at) due_at
            FROM finance_sync_states st JOIN finance_connections f
              ON f.id=st.shop_id AND f.organization_id=st.organization_id AND f.user_id=st.user_id
            WHERE f.enabled=TRUE AND f.status='ACTIVE' AND st.next_at<=UTC_TIMESTAMP(6)
              AND (st.lease_until IS NULL OR st.lease_until<UTC_TIMESTAMP(6))
              AND NOT EXISTS(SELECT 1 FROM finance_api_pacing pace
                WHERE pace.platform=f.platform AND pace.channel=st.channel AND pace.next_allowed_at>UTC_TIMESTAMP(6))
              AND NOT EXISTS(SELECT 1 FROM finance_sync_states busy
                WHERE busy.organization_id=st.organization_id AND busy.user_id=st.user_id AND busy.shop_id=st.shop_id
                  AND busy.lease_until>UTC_TIMESTAMP(6))
            )
            , candidates AS (
              SELECT eligible.*,ROW_NUMBER() OVER (PARTITION BY platform ORDER BY
                wallet_priority,history_rank,priority_requested_at IS NULL,priority_requested_at,recovery_rank,due_at,shop_id,channel) platform_rank
              FROM eligible WHERE ? OR history_rank=0
            )
            SELECT organization_id,user_id,shop_id,channel,platform FROM candidates WHERE platform_rank<=32
            ORDER BY wallet_priority,history_rank,priority_requested_at IS NULL,priority_requested_at,recovery_rank,due_at,shop_id,channel
            """.formatted(FinanceSyncRange.historicalRank("st.checkpoint_json","f.timezone",true)),historyAllowed);
        if(due.isEmpty())return null;
        var tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(db.getDataSource())));
        for(var candidate:due){
            var permit=platforms.computeIfAbsent(text(candidate.get("platform")),ignored->new Semaphore(2));
            if(!permit.tryAcquire())continue;
            Claim result=null;
            try{
                result=tx.execute(transaction->{
                    Object[] shop={candidate.get("organization_id"),candidate.get("user_id"),candidate.get("shop_id")};
                    var locked=db.queryForList("""
                        SELECT id FROM finance_connections WHERE organization_id=? AND user_id=? AND id=?
                          AND enabled=TRUE AND status='ACTIVE' FOR UPDATE SKIP LOCKED
                        """,shop);
                    if(locked.isEmpty())return null;
                    Long busy=db.queryForObject("SELECT COUNT(*) FROM finance_sync_states WHERE organization_id=? AND user_id=? AND shop_id=? AND lease_until>UTC_TIMESTAMP(6)",Long.class,shop);
                    if(busy!=null&&busy>0)return null;
                    var rows=db.queryForList("""
                        SELECT st.*,f.timezone,f.currency,f.platform FROM finance_sync_states st JOIN finance_connections f
                          ON f.id=st.shop_id AND f.organization_id=st.organization_id AND f.user_id=st.user_id
                        WHERE st.organization_id=? AND st.user_id=? AND st.shop_id=? AND st.channel=?
                          AND st.next_at<=UTC_TIMESTAMP(6) AND (st.lease_until IS NULL OR st.lease_until<UTC_TIMESTAMP(6))
                        """,shop[0],shop[1],shop[2],candidate.get("channel"));
                    if(rows.isEmpty())return null;
                    if(!FinanceRefundPacing.reserve(repo,rows.getFirst()))return null;
                    if(FinanceShopeeWalletSync.CHANNEL.equals(candidate.get("channel"))
                            && !FinanceRefundPacing.reserve(repo,"SHOPEE",FinanceShopeeWalletSync.CHANNEL))return null;
                    String token=UUID.randomUUID().toString();
                    int updated=db.update("""
                        UPDATE finance_sync_states SET lease_until=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 10 MINUTE),
                          lease_token=?,status='RUNNING' WHERE organization_id=? AND user_id=? AND shop_id=? AND channel=?
                          AND (lease_until IS NULL OR lease_until<UTC_TIMESTAMP(6))
                        """,token,shop[0],shop[1],shop[2],candidate.get("channel"));
                    if(updated!=1)return null;
                    rows.getFirst().put("lease_token",token);
                    return new Claim(rows.getFirst(),token,permit);
                });
                if(result!=null)return result;
            }finally{if(result==null)permit.release();}
        }
        return null;
    }
}
