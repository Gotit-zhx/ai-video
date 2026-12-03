package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.auth.PlatformPrincipal;
import com.yingdao.aicommerce.common.exception.*;
import com.yingdao.aicommerce.storage.OssStorageService;
import com.yingdao.aicommerce.product.mapper.ProductCaptureSkuMapper;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import com.yingdao.aicommerce.product.web.ProductCaptureTemplateController;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.time.Duration;
import java.math.BigDecimal;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named="CAPTURE_TEMPLATE_QA_JDBC",matches=".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProductCaptureTemplateMySqlTest {
    JdbcTemplate db;ProductCaptureTemplateService service;CommerceImageArchive archive;
    PlatformPrincipal owner=ProductCaptureTemplateServiceTest.user("qa-org","product:edit");
    ObjectMapper json=new ObjectMapper();byte[] png;
    @BeforeAll void setup()throws Exception{
        String url=System.getenv("CAPTURE_TEMPLATE_QA_JDBC");
        assertTrue(url.matches("jdbc:mysql://[^/]+/capture_template_qa_[a-f0-9]+\\?.*"),"Only a disposable capture_template_qa schema is permitted");
        var ds=new DriverManagerDataSource(url,System.getenv("CAPTURE_TEMPLATE_QA_USER"),System.getenv("CAPTURE_TEMPLATE_QA_PASSWORD"));
        db=new JdbcTemplate(ds);
        try(var connection=ds.getConnection()){
            ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V160__product_capture_templates.sql"));
            ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V189__capture_template_drafts.sql"));
        }
        var buffer=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(128,128,BufferedImage.TYPE_INT_RGB),"png",buffer);png=buffer.toByteArray();
    }
    @BeforeEach void reset(){
        db.update("DELETE FROM product_capture_templates");db.update("DELETE FROM product_capture_template_images");
        archive=mock(CommerceImageArchive.class);when(archive.usesOss()).thenReturn(true);
        when(archive.store(anyString(),any())).thenAnswer(call->{String org=call.getArgument(0);byte[] bytes=call.getArgument(1);return new CommerceImageArchive.Archived(CommerceImageArchive.sha(org.getBytes())+"/"+CommerceImageArchive.sha(bytes),CommerceImageArchive.sha(bytes),"image/png",bytes.length);});
        when(archive.read(anyString(),anyString())).thenReturn(new CommerceDesignImageGateway.Reference("image/png",Base64.getEncoder().encodeToString(png)));
        service=new ProductCaptureTemplateService(db,archive,json);
    }
    ProductCaptureTemplateService.Save value(long version,String name,String image){return new ProductCaptureTemplateService.Save(version,name,"",List.of(new ProductCaptureTemplateService.Variant(UUID.randomUUID().toString(),"正面",image,List.of(new ProductCaptureTemplateService.Color(UUID.randomUUID().toString(),"白色","#fff","001")),"A01")));}
    String upload(){return service.upload(new MockMultipartFile("file","layout.png","image/png",png),owner).id();}
    @Test void printDraftSkuMapperReadsSavedCodesAndDimensionsInOrder() throws Exception {
        var ds = Objects.requireNonNull(db.getDataSource());
        var config = new Configuration(new Environment("print-draft", new JdbcTransactionFactory(), ds));
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(ProductCaptureSkuMapper.class);
        try (var session = new SqlSessionFactoryBuilder().build(config).openSession();
             var statement = session.getConnection().createStatement()) {
            statement.execute("""
                    CREATE TEMPORARY TABLE product_capture_skus (
                        id VARCHAR(36) PRIMARY KEY, organization_id VARCHAR(36), capture_id VARCHAR(36),
                        sku_key VARCHAR(160), seller_sku VARCHAR(160), attributes_json JSON, sort_order INT
                    ) ENGINE=InnoDB
                    """);
            statement.executeUpdate("""
                    INSERT INTO product_capture_skus VALUES
                    ('2','qa-org','draft','black-m','STYLE-BK-M','{"Color":"Black","Size":"M"}',1),
                    ('1','qa-org','draft','red-s','STYLE-RD-S','{"Color":"Red","Size":"S"}',0),
                    ('3','other','draft','foreign','OTHER','{}',0),
                    ('4','qa-org','other-draft','other','OTHER','{}',0)
                    """);
            var rows = session.getMapper(ProductCaptureSkuMapper.class).selectPrintDraftSkus("qa-org", "draft");
            var variants = rows.stream().map(row -> ProductPrintImagePlan.variant(row, json)).toList();
            assertEquals(List.of("red-s", "black-m"), variants.stream().map(ProductPrintImagePlan.Variant::key).toList());
            assertEquals(List.of("STYLE-RD-S", "STYLE-BK-M"), variants.stream().map(ProductPrintImagePlan.Variant::sku).toList());
            assertEquals(List.of("Red", "Black"), variants.stream().map(ProductPrintImagePlan.Variant::color).toList());
            assertEquals(List.of("S", "M"), variants.stream().map(ProductPrintImagePlan.Variant::size).toList());
        }
    }

    @Test void persistsAndReadsSingleStyleAndCodesWithTenantScopedImageReferences(){
        String image=upload(),id=UUID.randomUUID().toString();var input=value(0,"我的模板",image);
        var saved=service.save(id,input,owner);assertEquals(1,saved.version());assertEquals(1,saved.variants().size());
        var restored=service.get(id,owner).variants().getFirst();
        assertEquals("A01",restored.styleCode());assertEquals("001",restored.colors().getFirst().colorCode());
        assertEquals("#FFFFFF",service.get(id,owner).variants().getFirst().colors().getFirst().hex());
        assertEquals(saved,service.save(id,input,owner));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM product_capture_templates",Integer.class));
        assertArrayEquals(png,Base64.getDecoder().decode(service.image(image,owner).dataBase64()));
        var other=ProductCaptureTemplateServiceTest.user("other-org","product:edit");
        assertEquals(0,service.list(0,50,other).total());
        assertEquals(HttpStatus.NOT_FOUND,assertThrows(BusinessException.class,()->service.get(id,other)).getStatus());
        assertEquals(HttpStatus.NOT_FOUND,assertThrows(BusinessException.class,()->service.image(image,other)).getStatus());
        assertEquals(HttpStatus.NOT_FOUND,assertThrows(BusinessException.class,()->service.save(UUID.randomUUID().toString(),input,other)).getStatus());
    }
    @Test void savesBackImageWithTenantOwnershipAndDistinguishesAnOldClientFromAnExplicitRemoval() throws Exception {
        var bitmap = new BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB);
        bitmap.setRGB(1, 1, 0x335511);
        var out = new ByteArrayOutputStream();
        ImageIO.write(bitmap, "png", out);
        var backFile = new MockMultipartFile("file", "back.png", "image/png", out.toByteArray());
        var other = ProductCaptureTemplateServiceTest.user("other-org", "product:edit");
        var foreignBack = service.upload(backFile, other).id();
        var back = service.upload(backFile, owner).id();
        var id = UUID.randomUUID().toString();
        var base = value(0, "A10", upload()).variants().getFirst();
        java.util.function.Function<String, ProductCaptureTemplateService.Variant> withBack = imageId ->
                new ProductCaptureTemplateService.Variant(base.id(), base.name(), base.imageId(), base.colors(), base.styleCode(),
                        base.sizes(), base.listingProfiles(), null, null, null, imageId);
        assertThrows(BusinessException.class, () -> service.save(id, new ProductCaptureTemplateService.Save(0,"A10","",
                List.of(withBack.apply(foreignBack))), owner));
        var saved = service.save(id, new ProductCaptureTemplateService.Save(0,"A10","",List.of(withBack.apply(back))), owner);
        var restored = service.requirePrintBase(id, owner).variants().getFirst();
        assertEquals(base.imageId(), restored.imageId());
        assertEquals(back, restored.backImageId());
        assertEquals("back.png", restored.backFilename());
        assertTrue(restored.backImage().endsWith("/images/" + back));
        var old = service.save(id, new ProductCaptureTemplateService.Save(saved.version(),"A10","",List.of(base)),owner);
        assertEquals(back, old.variants().getFirst().backImageId());
        service.save(id, new ProductCaptureTemplateService.Save(old.version(),"A10","",List.of(withBack.apply(""))),owner);
        restored = service.requirePrintBase(id, owner).variants().getFirst();
        assertNull(restored.backImageId());
        assertEquals(base.imageId(), restored.imageId());
    }

    @Test void templateMaterialSurvivesOlderClientsAndCanBeClearedExplicitly() {
        String id = UUID.randomUUID().toString();
        var original = value(0, "A12", upload()).variants().getFirst();
        var profile = new ProductPrintListingProfile("TIKTOK_SHOP", "PH", "", null, null, "", "", "", List.of());
        java.util.function.Function<String, ProductCaptureTemplateService.Variant> withMaterial = material ->
                new ProductCaptureTemplateService.Variant(original.id(), original.name(), original.imageId(),
                        original.colors(), original.styleCode(), List.of(), List.of(profile.withMaterial(material)));
        var saved = service.save(id, new ProductCaptureTemplateService.Save(0,"A12","",List.of(withMaterial.apply("混纺"))),owner);
        var previousClient = service.save(id,new ProductCaptureTemplateService.Save(saved.version(),"A12","",
                List.of(withMaterial.apply(null))),owner);
        assertEquals("混纺", previousClient.variants().getFirst().listingProfiles().getFirst().material());
        service.save(id,new ProductCaptureTemplateService.Save(previousClient.version(),"A12","",
                List.of(withMaterial.apply(""))),owner);
        var material = service.get(id,owner).variants().getFirst().listingProfiles().getFirst().material();
        assertTrue(material == null || material.isEmpty());
    }

    @Test void sharedAttributesSurviveDraftsOldEditorsAndRemovalOfTheFirstStyle() {
        String id = UUID.randomUUID().toString();
        String image = upload();
        var original = value(0, "上衣", image).variants().getFirst();
        var legacyOffer = new ProductPrintListingProfile("TIKTOK_SHOP", "PH", "", null, null, "", "", "", List.of(), "棉");
        var first = new ProductCaptureTemplateService.Variant(original.id(), "圆领", image, original.colors(), "A01",
                List.of(), List.of(legacyOffer));
        var second = new ProductCaptureTemplateService.Variant(UUID.randomUUID().toString(), "斜肩", image, original.colors(), "A02");
        var both = List.of(first, second);
        var originalFacts = Map.of("neckline", "Crew neck", "design", "Applique", "design2", "Embroidered");
        var saved = service.save(id, new ProductCaptureTemplateService.Save(0,"上衣","",both,false,List.of(),originalFacts), owner);
        assertEquals(originalFacts, service.requirePrintBase(id,owner).fixedAttributes());
        assertEquals("棉", saved.variants().getFirst().listingProfiles().getFirst().material());

        var newFacts = Map.of("neckline", "V neck", "material","混纺");
        var editable = service.save(id, new ProductCaptureTemplateService.Save(saved.version(),"上衣","",both,true,List.of(),newFacts),owner);
        assertEquals(newFacts, service.get(id,owner).fixedAttributes());
        assertEquals(originalFacts, service.requirePrintBase(id,owner).fixedAttributes());
        // A pre-upgrade editor sends stale site material and no top-level facts.
        var promoted = service.save(id, new ProductCaptureTemplateService.Save(editable.version(),"上衣","",both),owner);
        assertEquals(newFacts, promoted.fixedAttributes());
        assertTrue(java.util.Objects.toString(promoted.variants().getFirst().listingProfiles().getFirst().material(), "").isEmpty());

        var removed = service.save(id, new ProductCaptureTemplateService.Save(promoted.version(), "上衣","", List.of(second),
                false, List.of(first.id()), Map.of("design","Plain")),owner);
        assertEquals(Map.of("material","混纺","design","Plain"), removed.fixedAttributes());
        var clear = new ProductCaptureTemplateService.Save(removed.version(), "上衣","", List.of(second), false,
                List.of(), Map.of("material",""));
        var result = service.save(id, clear, owner);
        assertEquals(Map.of("material",""), service.requirePrintBase(id,owner).fixedAttributes());
        assertEquals(result.version(),service.save(id, clear, owner).version());
    }

    @Test void masterChartIsIndependentAndSurvivesOlderEditorsAndStyleRemoval() {
        String id = UUID.randomUUID().toString();
        String image = upload();
        var small = new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(), "S", "S", BigDecimal.valueOf(66), null, null, null);
        var colorSmall = new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(), "S", "S", BigDecimal.valueOf(68), null, null, null);
        var large = new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(), "L", "L", null, null, null, null);
        var white = new ProductCaptureTemplateService.Color(UUID.randomUUID().toString(), "白色", "#fff", "WH", List.of(colorSmall));
        var first = new ProductCaptureTemplateService.Variant(UUID.randomUUID().toString(), "圆领", image, List.of(white), "A01", List.of(small));
        var second = new ProductCaptureTemplateService.Variant(UUID.randomUUID().toString(), "斜肩", image, List.of(white), "A02");
        var styles = List.of(first, second);
        var legacy = service.save(id, new ProductCaptureTemplateService.Save(0,"上衣","",styles),owner);
        db.update("UPDATE product_capture_templates SET content_json=JSON_REMOVE(content_json,'$[0].masterSizes') WHERE id=?", id);
        var originalMaster = service.get(id,owner).masterSizes();
        assertEquals(List.of("S"), originalMaster.stream().map(ProductCaptureTemplateService.Size::sizeCode).toList());
        assertEquals(66, originalMaster.getFirst().chestCm().intValueExact());
        var changed = new ProductCaptureTemplateService.Save(legacy.version(),"上衣","",styles,true,List.of(),null,List.of(large));
        var draft = service.save(id, changed, owner);
        assertEquals(draft, service.save(id, changed, owner));
        assertEquals(List.of(large), service.get(id,owner).masterSizes());
        assertEquals(originalMaster, service.requirePrintBase(id,owner).masterSizes());
        var oldEditor = new ProductCaptureTemplateService.Save(draft.version(),"上衣","",List.of(second),false,List.of(first.id()));
        var published = service.save(id, oldEditor, owner);
        assertEquals(List.of(large), service.get(id,owner).masterSizes());
        assertEquals(List.of(colorSmall), published.variants().getFirst().colors().getFirst().sizes());
        assertTrue(published.variants().getFirst().sizes().isEmpty());
        var clear = new ProductCaptureTemplateService.Save(published.version(),"上衣","",List.of(second),false,List.of(),null,List.of());
        service.save(id,clear,owner);
        assertEquals(List.of(), service.get(id,owner).masterSizes());
        assertEquals(List.of(colorSmall), service.get(id,owner).variants().getFirst().colors().getFirst().sizes());
    }

    @Test void oldDraftShowsAllMeasuredSizesAndMasterDeletionsSurviveReload() {
        String id = UUID.randomUUID().toString();
        var rows = new ArrayList<ProductCaptureTemplateService.Size>();
        var emptyRows = new ArrayList<ProductCaptureTemplateService.Size>();
        var codes = List.of("S","M","L","XL","2XL","3XL");
        for (int i = 0; i < codes.size(); i++) {
            rows.add(new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(), codes.get(i), codes.get(i),
                    BigDecimal.valueOf(66 + 2*i), BigDecimal.valueOf(48 + 2*i),
                    BigDecimal.valueOf(28 + i), BigDecimal.valueOf(28 + i)));
            emptyRows.add(new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(), "", "", null, null, null, null));
        }
        var apricot = new ProductCaptureTemplateService.Color(UUID.randomUUID().toString(), "杏色", "#F5EBD2", "APR", emptyRows);
        var white = new ProductCaptureTemplateService.Color(UUID.randomUUID().toString(), "白色", "#FAFAFA", "WH", rows);
        var style = new ProductCaptureTemplateService.Variant(UUID.randomUUID().toString(), "弹力短袖", upload(), List.of(apricot,white), "A10");
        var styles = List.of(style);
        service.save(id, new ProductCaptureTemplateService.Save(0,"SWEET ME A10","",styles,true,List.of(),null,List.of()),owner);
        db.update("UPDATE product_capture_templates SET draft_json=JSON_REMOVE(draft_json,'$.variants[0].masterSizes') WHERE id=?",id);
        String select = "SELECT version,fingerprint,draft_json FROM product_capture_templates WHERE id=?";
        var before = db.queryForMap(select,id);

        var opened = service.list(0,50,owner).items().getFirst();
        assertTrue(opened.draft());
        assertEquals(codes, opened.masterSizes().stream().map(ProductCaptureTemplateService.Size::sizeCode).toList());
        for (int i = 0; i < rows.size(); i++) {
            var size = opened.masterSizes().get(i);
            assertEquals(66 + 2*i, size.chestCm().intValueExact());
            assertEquals(48 + 2*i, size.lengthCm().intValueExact());
            assertEquals(28 + i, size.shoulderCm().intValueExact());
            assertEquals(28 + i, size.sleeveCm().intValueExact());
        }
        assertEquals(opened.masterSizes(), service.get(id,owner).masterSizes());
        assertEquals(opened.masterSizes(), opened.variants().getFirst().styleMasterSizes());
        assertEquals(before, db.queryForMap(select,id));

        var five = opened.masterSizes().subList(0,5);
        var trimmed = service.save(id, new ProductCaptureTemplateService.Save(opened.version(),"上衣","",styles,true,List.of(),null,five),owner);
        assertEquals(five, service.get(id,owner).masterSizes());
        assertEquals(6, trimmed.variants().getFirst().colors().getLast().sizes().size());
        var cleared = service.save(id, new ProductCaptureTemplateService.Save(trimmed.version(),"上衣","",styles,true,List.of(),null,List.of()),owner);
        service.save(id,new ProductCaptureTemplateService.Save(cleared.version(),"上衣（改名）","",styles,true),owner);
        assertEquals(List.of(), service.get(id,owner).masterSizes());
        assertEquals(6, service.get(id,owner).variants().getFirst().colors().getLast().sizes().size());
    }

    @Test void legacyColorsContributeDistinctCodesAndLeaveConflictingMeasurementsForTheEditor() {
        String id = UUID.randomUUID().toString(), image = upload();
        var small = new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(),"Small","S",BigDecimal.valueOf(66),BigDecimal.valueOf(48),null,null);
        var alternate = new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(),"Small","S",BigDecimal.valueOf(69),BigDecimal.valueOf(48),BigDecimal.valueOf(28),null);
        var medium = new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(),"Medium","M",null,null,null,null);
        var white = new ProductCaptureTemplateService.Color(UUID.randomUUID().toString(),"白色","#FAFAFA","WH",List.of(small));
        var red = new ProductCaptureTemplateService.Color(UUID.randomUUID().toString(),"红色","#AA0000","RD",List.of(alternate,medium));
        var first = new ProductCaptureTemplateService.Variant(UUID.randomUUID().toString(),"圆领",image,List.of(white),"A10");
        var second = new ProductCaptureTemplateService.Variant(UUID.randomUUID().toString(),"斜肩",image,List.of(red),"A12");
        service.save(id, new ProductCaptureTemplateService.Save(0,"上衣","",List.of(first,second),false,List.of(),null,List.of()),owner);
        db.update("UPDATE product_capture_templates SET content_json=JSON_REMOVE(content_json,'$[0].masterSizes') WHERE id=?",id);
        var opened = service.get(id,owner);
        var master = opened.masterSizes();
        assertTrue(opened.variants().stream().allMatch(v -> master.equals(v.styleMasterSizes())));
        assertEquals(List.of("S","M"),master.stream().map(ProductCaptureTemplateService.Size::sizeCode).toList());
        assertNull(master.getFirst().chestCm());
        assertEquals(48,master.getFirst().lengthCm().intValueExact());
        assertEquals(28,master.getFirst().shoulderCm().intValueExact());
        assertNull(master.getFirst().sleeveCm());
        assertEquals(66,opened.variants().getFirst().colors().getFirst().sizes().getFirst().chestCm().intValueExact());
        assertEquals(69,opened.variants().getLast().colors().getFirst().sizes().getFirst().chestCm().intValueExact());

        // Older clients omit the master field even when removing the style that supplied the M row.
        service.save(id,new ProductCaptureTemplateService.Save(opened.version(),"改名","",List.of(first),false,List.of(second.id())),owner);
        assertEquals(master,service.get(id,owner).masterSizes());
    }

    @Test void keepsIndependentStyleMasterChartsAcrossDraftsReorderingAndOldEditorSaves() {
        String id = UUID.randomUUID().toString(), image = upload();
        var small = new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(), "Small", "S",
                BigDecimal.valueOf(66), BigDecimal.valueOf(48), BigDecimal.valueOf(28), BigDecimal.valueOf(28));
        var large = new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(), "Large", "L",
                BigDecimal.valueOf(72), BigDecimal.valueOf(54), BigDecimal.valueOf(31), BigDecimal.valueOf(31));
        var white = new ProductCaptureTemplateService.Color(UUID.randomUUID().toString(), "白色", "#FFFFFF", "WH", List.of(large));
        var first = new ProductCaptureTemplateService.Variant(UUID.randomUUID().toString(), "圆领", image, List.of(white), "A01");
        var second = new ProductCaptureTemplateService.Variant(UUID.randomUUID().toString(), "斜肩", image, List.of(white), "A02");
        var legacyChart = List.of(small, large);
        var legacy = service.save(id, new ProductCaptureTemplateService.Save(0, "上衣", "", List.of(first, second),
                false, List.of(), null, legacyChart), owner);
        assertTrue(legacy.variants().stream().allMatch(v -> legacyChart.equals(v.styleMasterSizes())));

        var changed = new ProductCaptureTemplateService.Save(legacy.version(), "上衣", "",
                List.of(withStyleChart(first, List.of(large)), withStyleChart(second, List.of())), true);
        var draft = service.save(id, changed, owner);
        assertEquals(draft, service.save(id, changed, owner));
        var restored = service.get(id, owner);
        assertEquals(List.of(large), restored.variants().getFirst().styleMasterSizes());
        assertEquals(List.of(), restored.variants().getLast().styleMasterSizes());
        assertEquals(legacyChart, restored.masterSizes());
        assertEquals(legacy.variants(), service.requirePrintBase(id, owner).variants());

        var reorder = new ProductCaptureTemplateService.Save(draft.version(), "上衣", "", List.of(second, first));
        var reordered = service.save(id, reorder, owner);
        assertEquals(reordered, service.save(id, reorder, owner));
        assertEquals(List.of(), reordered.variants().getFirst().styleMasterSizes());
        assertEquals(List.of(large), reordered.variants().getLast().styleMasterSizes());
        assertTrue(reordered.variants().stream().allMatch(v -> v.sizes().isEmpty()));
        assertTrue(reordered.variants().stream().allMatch(v -> v.colors().equals(List.of(white))));

        var remove = new ProductCaptureTemplateService.Save(reordered.version(), "上衣", "",
                List.of(first), false, List.of(second.id()));
        service.save(id, remove, owner);
        assertEquals(List.of(large), service.get(id, owner).variants().getFirst().styleMasterSizes());
        assertEquals(legacyChart, service.get(id, owner).masterSizes());
    }

    private ProductCaptureTemplateService.Variant withStyleChart(ProductCaptureTemplateService.Variant v,
                                                                  List<ProductCaptureTemplateService.Size> chart) {
        return new ProductCaptureTemplateService.Variant(v.id(), v.name(), v.imageId(), v.colors(), v.styleCode(),
                v.sizes(), v.listingProfiles(), null, null, chart);
    }

    @Test void canFinishLegacyDraftAfterRepairingEachIndependentStyleChart() {
        String id = UUID.randomUUID().toString();
        var first = value(0, "上衣", upload()).variants().getFirst();
        var second = new ProductCaptureTemplateService.Variant(UUID.randomUUID().toString(), "斜肩", first.imageId(),
                first.colors(), "A02");
        var blank = new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(), "", "", null, null, null, null);
        var small = new ProductCaptureTemplateService.Size(blank.id(), "Small", "S", null, null, null, null);
        var oldDraft = service.save(id, new ProductCaptureTemplateService.Save(0, "上衣", "", List.of(first, second),
                true, List.of(), null, List.of(blank)), owner);
        var repaired = withStyleChart(first, List.of(small));
        var stillInherited = new ProductCaptureTemplateService.Save(oldDraft.version(), "上衣", "", List.of(repaired, second));
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(BusinessException.class, () -> service.save(id, stillInherited, owner)).getStatus());
        var stillIncomplete = new ProductCaptureTemplateService.Save(oldDraft.version(), "上衣", "",
                List.of(repaired, withStyleChart(second, List.of(blank))));
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(BusinessException.class, () -> service.save(id, stillIncomplete, owner)).getStatus());
        var completed = new ProductCaptureTemplateService.Save(oldDraft.version(), "上衣", "",
                List.of(repaired, withStyleChart(second, List.of())));
        service.save(id, completed, owner);
        var published = service.requirePrintBase(id, owner);
        assertFalse(published.draft());
        assertEquals(List.of(small), published.variants().getFirst().styleMasterSizes());
        assertEquals(List.of(), published.variants().getLast().styleMasterSizes());
        assertEquals(List.of(blank), published.masterSizes());
    }

    @Test void savesIndependentColorSizesAndPreservesThemOnOlderClientWrites() {
        String id = UUID.randomUUID().toString();
        String image = upload();
        String style = UUID.randomUUID().toString();
        String white = UUID.randomUUID().toString();
        String black = UUID.randomUUID().toString();
        var small = new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(), "S", "S",
                null, null, null, null);
        var medium = new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(), "M", "M",
                null, null, null, null);
        var colors = List.of(new ProductCaptureTemplateService.Color(white, "White", "#FFFFFF", "WH", List.of(small)),
                new ProductCaptureTemplateService.Color(black, "Black", "#111111", "BK", List.of(medium)));
        var variant = new ProductCaptureTemplateService.Variant(style, "Shirt", image, colors, "A01", List.of(small, medium));
        var saved = service.save(id, new ProductCaptureTemplateService.Save(0, "Sizes", "", List.of(variant)), owner);
        assertEquals(colors, service.get(id, owner).variants().getFirst().colors());

        var olderColors = List.of(new ProductCaptureTemplateService.Color(white, "White", "#FFFFFF", "WH"),
                new ProductCaptureTemplateService.Color(black, "Black", "#111111", "BK"));
        var olderVariant = new ProductCaptureTemplateService.Variant(style, "Edited shirt", image, olderColors, "A01");
        service.save(id, new ProductCaptureTemplateService.Save(saved.version(), "Sizes", "", List.of(olderVariant)), owner);
        var restored = service.get(id, owner).variants().getFirst();
        assertEquals("Edited shirt", restored.name());
        assertEquals(colors, restored.colors());
    }

    @Test void editsMultipleStylesWithoutLosingColorSizesAndKeepsThePublishedVersionAvailable() {
        String id = UUID.randomUUID().toString(), image = upload();
        var first = value(0,"斜肩",image).variants().getFirst();
        var medium = new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(),"M","M",null,null,null,null);
        var black = new ProductCaptureTemplateService.Color(UUID.randomUUID().toString(),"Black","#000000","BK",List.of(medium));
        var second = new ProductCaptureTemplateService.Variant(UUID.randomUUID().toString(),"圆领",image,List.of(black),"B02");
        var saved = service.save(id, new ProductCaptureTemplateService.Save(0,"款式","",List.of(first,second)),owner);
        var oldColor = new ProductCaptureTemplateService.Color(black.id(),black.name(),black.hex(),black.colorCode());
        var edited = new ProductCaptureTemplateService.Variant(second.id(),"常规圆领",image,List.of(oldColor),"B02");
        saved = service.save(id, new ProductCaptureTemplateService.Save(saved.version(),"款式","",List.of(first,edited)),owner);
        var persisted = saved.variants().get(1);
        assertEquals("常规圆领",persisted.name());
        assertEquals(List.of(medium),persisted.colors().getFirst().sizes());
        var partial = new ProductCaptureTemplateService.Variant(UUID.randomUUID().toString(),"",null,List.of(),"");
        var draft = service.save(id,new ProductCaptureTemplateService.Save(saved.version(),"下一版","",List.of(first,edited,partial),true),owner);
        assertEquals(3,draft.variants().size());
        var available = service.requirePrintBase(id,owner);
        assertEquals(draft.version(),available.version());
        assertFalse(available.draft());
        assertEquals(saved.variants(),available.variants());
        assertEquals("款式",available.name());
        var oldEditor = new ProductCaptureTemplateService.Save(draft.version(),"款式","",List.of(first));
        assertEquals(HttpStatus.CONFLICT, assertThrows(BusinessException.class, () -> service.save(id,oldEditor,owner)).getStatus());
        assertEquals(3,service.get(id,owner).variants().size());
        var remove = new ProductCaptureTemplateService.Save(draft.version(),"款式","",List.of(first), false,
                List.of(edited.id(), partial.id()));
        var reduced = service.save(id,remove,owner);
        assertEquals(1,reduced.variants().size());
        assertEquals(reduced,service.save(id,remove,owner));
    }

    @Test void savesPartialDraftsWithoutReplacingTheLastUsableStyle() {
        String id = UUID.randomUUID().toString();
        var partial = new ProductCaptureTemplateService.Variant(UUID.randomUUID().toString(), "", null, List.of(), "A");
        var draft = new ProductCaptureTemplateService.Save(0, "草稿", "", List.of(partial), true);
        var saved = service.save(id, draft, owner);
        assertTrue(saved.draft());
        assertNull(service.get(id, owner).variants().getFirst().image());
        assertEquals(id, service.settingsScope(id, owner, true));
        assertEquals(0, service.list(0, 50, true, owner).total());
        assertEquals(saved, service.save(id, draft, owner));

        var usable = service.save(id, value(saved.version(), "可用款式", upload()), owner);
        assertFalse(usable.draft());
        var edited = service.save(id, new ProductCaptureTemplateService.Save(
                usable.version(), "继续编辑", "", List.of(partial), true), owner);
        assertEquals("继续编辑", service.get(id, owner).name());
        assertTrue(edited.draft());
        assertEquals("可用款式", service.list(0, 50, true, owner).items().getFirst().name());
    }
    @Test void readsLegacyJsonWithoutCodesAndRequiresCodesOnNextSave() {
        String image=upload(),id=UUID.randomUUID().toString();var input=value(0,"legacy",image);service.save(id,input,owner);
        var legacy=new ArrayList<Map<String,Object>>();
        var v=new LinkedHashMap<String,Object>();v.put("id",input.variants().getFirst().id());v.put("name","正面");v.put("imageId",image);
        v.put("colors",List.of(Map.of("id",UUID.randomUUID().toString(),"name","白色","hex","#FFFFFF")));legacy.add(v);
        db.update("UPDATE product_capture_templates SET content_json=? WHERE id=?",json.writeValueAsString(legacy),id);
        var restored=service.get(id,owner).variants().getFirst();
        assertNull(restored.styleCode());assertNull(restored.colors().getFirst().colorCode());
        var incomplete=new ProductCaptureTemplateService.Variant(restored.id(),restored.name(),image,restored.colors(),restored.styleCode());
        assertThrows(BusinessException.class,()->service.save(id,new ProductCaptureTemplateService.Save(1,"legacy","",List.of(incomplete)),owner));
    }
    @Test void codeEditsRoundTripAndStaleCodeChangesConflict() {
        String image=upload(),id=UUID.randomUUID().toString();var created=value(0,"codes",image);service.save(id,created,owner);
        var v=created.variants().getFirst();var c=v.colors().getFirst();
        var update=new ProductCaptureTemplateService.Save(1,"codes","",List.of(new ProductCaptureTemplateService.Variant(v.id(),v.name(),image,List.of(new ProductCaptureTemplateService.Color(c.id(),c.name(),c.hex()," bk "))," b02 ")));
        service.save(id,update,owner);
        var restored=service.get(id,owner).variants().getFirst();assertEquals("B02",restored.styleCode());assertEquals("BK",restored.colors().getFirst().colorCode());
        var stale=new ProductCaptureTemplateService.Save(1,"codes","",created.variants());
        assertEquals(HttpStatus.CONFLICT,assertThrows(BusinessException.class,()->service.save(id,stale,owner)).getStatus());
        assertEquals("B02",service.get(id,owner).variants().getFirst().styleCode());
    }
    @Test void duplicateUploadsAreStableAndStaleUpdatesCannotOverwriteNewerEdits(){
        String image=upload();assertEquals(image,upload());assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM product_capture_template_images",Integer.class));
        String id=UUID.randomUUID().toString();var created=value(0,"original",image);service.save(id,created,owner);
        var update=value(1,"newer",image);assertEquals(2,service.save(id,update,owner).version());
        assertEquals(2,service.save(id,update,owner).version());
        assertEquals(HttpStatus.CONFLICT,assertThrows(BusinessException.class,()->service.save(id,value(1,"stale",image),owner)).getStatus());
        assertEquals("newer",service.get(id,owner).name());
        service.save(UUID.randomUUID().toString(),value(0,"second",image),owner);
        assertEquals(2,service.list(0,1,owner).total());assertEquals(1,service.list(1,1,owner).items().size());
    }
    @Test void controllerRejectsAnonymousAndReadonlySavesAndServesAuthenticatedImage()throws Exception{
        String image=upload();var mvc=MockMvcBuilders.standaloneSetup(new ProductCaptureTemplateController(service)).setControllerAdvice(new GlobalExceptionHandler()).setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver()).build();
        SecurityContextHolder.clearContext();
        mvc.perform(get("/api/v1/product-capture-templates")).andExpect(status().isUnauthorized());
        var readonly=ProductCaptureTemplateServiceTest.user("qa-org","product:view");
        try{
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(readonly,"",readonly.getAuthorities()));
            mvc.perform(put("/api/v1/product-capture-templates/"+UUID.randomUUID()).contentType("application/json").content(json.writeValueAsString(value(0,"x",image)))).andExpect(status().isForbidden());
            mvc.perform(get("/api/v1/product-capture-templates/images/"+image)).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andExpect(content().bytes(png));
        }finally{SecurityContextHolder.clearContext();}
    }
    @Test @EnabledIfEnvironmentVariable(named="CAPTURE_TEMPLATE_QA_REAL_OSS",matches="true")
    void realOssRoundTripWithDisposableOrganization()throws Exception{
        String org=UUID.randomUUID().toString();var user=ProductCaptureTemplateServiceTest.user(org,"product:edit");
        String bucket=System.getenv("CAPTURE_TEMPLATE_QA_OSS_BUCKET"),endpoint=System.getenv("CAPTURE_TEMPLATE_QA_OSS_ENDPOINT");
        var oss=new OssStorageService(bucket,"cn-chengdu",endpoint,endpoint,"",Duration.ofMinutes(5),false,null,System.getenv("CAPTURE_TEMPLATE_QA_OSS_CREDENTIALS"),"","");
        var realArchive=new CommerceImageArchive(Files.createTempDirectory("capture-template-qa-").toString(),oss);
        var real=new ProductCaptureTemplateService(db,realArchive,json);String image=null;
        try{
            var uploaded=real.upload(new MockMultipartFile("file","qa.png","image/png",png),user);image=uploaded.id();
            assertArrayEquals(png,Base64.getDecoder().decode(real.image(image,user).dataBase64()));
            var stored=real.save(UUID.randomUUID().toString(),value(0,"OSS QA",image),user);assertEquals(image,real.get(stored.id(),user).variants().getFirst().imageId());
            String key=db.queryForObject("SELECT storage_key FROM product_capture_template_images WHERE organization_id=? AND id=?",String.class,org,image);
            assertTrue(oss.exists(oss.commerceImageLocation(key)));assertFalse(stored.variants().getFirst().image().contains("oss://"));
        }finally{
            if(image!=null){String key=db.queryForObject("SELECT storage_key FROM product_capture_template_images WHERE organization_id=? AND id=?",String.class,org,image);oss.delete(oss.commerceImageLocation(key));}
            db.update("DELETE FROM product_capture_templates WHERE organization_id=?",org);db.update("DELETE FROM product_capture_template_images WHERE organization_id=?",org);oss.close();
        }
    }
}
