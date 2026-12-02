package com.yingdao.aicommerce.finance;

import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.ObjectMapper;
import static com.yingdao.aicommerce.finance.FinanceData.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="FINANCE_QA_JDBC",matches=".+")
class FinanceCostMatchGapsIntegrationTest {
    @Test void countsOrdersOnceAndKeepsZeroReviewAndUnrecordedMatchesSeparate() throws Exception {
        try(var connection=FinanceCostQueueIntegrationTest.connect()){
            var db=FinanceCostQueueIntegrationTest.db(connection);
            db.execute("CREATE TEMPORARY TABLE test_cost_members (order_record_id VARCHAR(64),organization_id VARCHAR(36),shop_id VARCHAR(36))");
            db.execute("CREATE TEMPORARY TABLE finance_order_costs (order_record_id VARCHAR(64),organization_id VARCHAR(36),status VARCHAR(16),data_json JSON)");
            db.execute("CREATE TEMPORARY TABLE finance_order_cost_jobs (order_record_id VARCHAR(64),organization_id VARCHAR(36),priority TINYINT)");
            Map<String,Object> noPrice=Map.of("costCode","SKU1","issue","缺少 2026-11 可用成本价");
            Map<String,Object> noModel=Map.of("issue","商品 SKU 与平台 SKU 均未匹配到唯一成本型号，请人工确认");
            Map<String,Object> warehouse=Map.of("issue","请配置成本仓，无法唯一匹配店铺国家");
            var json=new ObjectMapper();
            for(var id:List.of("no-price","no-model","mixed","other","review","ready","no-result","queued","outside-shop","unknown"))
                db.update("INSERT INTO test_cost_members VALUES(?,'org',?)",id,id.equals("outside-shop")?"outside":"shop");
            db.update("INSERT INTO test_cost_members VALUES(NULL,'org','shop')");
            for(var entry:Map.of("no-price",List.of(noPrice,noPrice),"no-model",List.of(noModel),"mixed",List.of(noPrice,noModel),
                    "other",List.of(warehouse),"queued",List.of(noModel),"outside-shop",List.of(noModel),
                    "review",List.of(Map.of("issue",FinanceOrderCosts.ZERO_PRICE_ISSUE))).entrySet())
                db.update("INSERT INTO finance_order_costs VALUES(?,'org','INCOMPLETE',?)",entry.getKey(),json.writeValueAsString(Map.of("lines",entry.getValue())));
            db.update("INSERT INTO finance_order_costs VALUES('unknown','org','INCOMPLETE',JSON_OBJECT())");
            db.update("INSERT INTO finance_order_costs VALUES('ready','org','READY',JSON_OBJECT())");
            db.update("INSERT INTO finance_order_cost_jobs VALUES('queued','org',1),('no-model','org',2)");
            var repo=new FinanceRepository(db,json){
                @Override Optional<Query> dashboardSettledMembers(Scope scope,Filter filter){
                    return Optional.of(new Query("SELECT * FROM test_cost_members WHERE organization_id=? AND shop_id=?",
                        List.of(scope.organizationId(),filter.shopId())));
                }
            };
            var scope=new Scope("org","user");
            var filter=new Filter(LocalDate.of(2026,11,1),LocalDate.of(2026,11,30),"shop","","","day");
            var result=new FinanceCostReport(repo).pendingMatchGaps(scope,filter,"SETTLED_ORDER","","");
            var counts=new HashMap<String,Long>();
            rows(result.get("counts")).forEach(row->counts.put(text(row.get("gap")),number(row.get("orders"))));
            assertEquals(Map.of("MATCHED_NO_PRICE",1L,"NO_MATCH",1L,"MIXED",1L,"MISSING_WAREHOUSE",1L,"UNRECORDED_REASON",1L,"NO_RESULT",1L,"QUEUED",1L,"MISSING_ORDER",1L),counts);
        }
    }
}
