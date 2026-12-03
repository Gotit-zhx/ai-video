package com.yingdao.aicommerce.product.application;
import com.yingdao.aicommerce.auth.PlatformPrincipal;
import com.yingdao.aicommerce.product.domain.*;
import com.yingdao.aicommerce.product.mapper.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;

@Service
public class CommercePublicationDrafts {
 public static final String PREFIX="/api/v1/commerce-publish-images/";
 /** The archive downloader still validates the capture, image row and pinned composition before reading bytes. */
 public static String archivedOriginalUrl(ProductCaptureImage image, ObjectMapper json) {
     String archive = image.getProcessedUrl(), original = image.getOriginalUrl();
     if (archive == null || !archive.startsWith(PREFIX) || original == null) return null;
     if (original.equals(archive + "?original")) return archive;
     String variantPrefix = archive + "?original&variant=";
     if (!original.startsWith(variantPrefix) || image.getSourceJson() == null) return null;
     String variant = original.substring(variantPrefix.length());
     try {
         if (!UUID.fromString(variant).toString().equalsIgnoreCase(variant)) return null;
         var source = json.readTree(image.getSourceJson());
         return variant.equals(source.path("printVariantId").asString(""))
                 && archive.equals(PREFIX + source.path("commerceStorageKey").asString("")) ? archive : null;
     } catch (IllegalArgumentException | tools.jackson.core.JacksonException invalid) {
         return null;
     }
 }
 private static final String HTML_ATTRIBUTES="(?:[^<>\"']|\"[^\"]*\"|'[^']*')*";
 private static final Pattern MEDIA_CONTENT=Pattern.compile("<(video|audio|iframe|object|svg|canvas)\\b"+HTML_ATTRIBUTES+">.*?</\\1\\s*>",Pattern.CASE_INSENSITIVE|Pattern.DOTALL);
 private static final Pattern MEDIA_TAG=Pattern.compile("</?(?:img|image|picture|source|video|audio|track|iframe|object|embed|svg|canvas)\\b"+HTML_ATTRIBUTES+">",Pattern.CASE_INSENSITIVE);
 private static final Pattern HTML_TAG=Pattern.compile("<[a-z][a-z0-9:-]*\\b"+HTML_ATTRIBUTES+">",Pattern.CASE_INSENSITIVE);
 private static final Pattern BACKGROUND_MEDIA=Pattern.compile("\\s+(?:background\\s*=\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s>]+)|style\\s*=\\s*(?:\"[^\"]*url\\s*\\([^\"]*\"|'[^']*url\\s*\\([^']*'))",Pattern.CASE_INSENSITIVE);
 private static final Pattern EMPTY_MEDIA_LINK=Pattern.compile("<a\\b"+HTML_ATTRIBUTES+">\\s*</a\\s*>",Pattern.CASE_INSENSITIVE);
 private static final Pattern SIZE_CHART_LABEL=Pattern.compile("^(?:size[ _-]*(?:chart|guide)|measurement[ _-]*chart|尺码表|尺碼表|尺寸表|尺码指南|尺碼指南)(?:\\s*[（(](?:cm|mm|inch|inches|厘米|英寸)[）)])?$",Pattern.CASE_INSENSITIVE);
 private final JdbcTemplate db;private final ProductCaptureService service;private final ProductCaptureMapper captures;
 private final ProductCaptureImageMapper images;private final ProductCaptureSkuMapper skus;private final ObjectMapper json;private final CommerceImageArchive archive;
 @org.springframework.beans.factory.annotation.Autowired
 private com.yingdao.aicommerce.shop.infrastructure.MarketplaceImageDownloader imageDownloader;
 @org.springframework.beans.factory.annotation.Autowired
 private CommerceDetailRestyleRevision restyles;
 public CommercePublicationDrafts(JdbcTemplate db,ProductCaptureService service,ProductCaptureMapper captures,ProductCaptureImageMapper images,ProductCaptureSkuMapper skus,ObjectMapper json,CommerceImageArchive archive){this.db=db;this.service=service;this.captures=captures;this.images=images;this.skus=skus;this.json=json;this.archive=archive;}
 @Transactional
 public String prepare(String execution,CommerceBatchItem item,int variant,List<Map<String,Object>> manifest,PlatformPrincipal user) {
  if(restyles!=null)restyles.lockExecution(execution,user.organizationId());
  db.update("INSERT IGNORE INTO commerce_batch_publications(organization_id,execution_id,item_id,variant_index,manifest_json) VALUES(?,?,?,?,?)",user.organizationId(),execution,item.id(),variant,json.writeValueAsString(manifest));
  var row=db.queryForMap("SELECT * FROM commerce_batch_publications WHERE organization_id=? AND execution_id=? AND item_id=? AND variant_index=? FOR UPDATE",user.organizationId(),execution,item.id(),variant);
  if(!json.readTree((String)row.get("manifest_json")).equals(json.valueToTree(manifest))){
   if(restyles==null)throw new IllegalArgumentException("发布素材已固定，不能覆盖已提交的商品");
   return restyles.refresh(user.organizationId(),execution,item.id(),variant,row,manifest);
  }
  if(row.get("capture_id")!=null)return (String)row.get("capture_id");
  var detail=service.get(item.captureId(),user);var original=detail.capture();
  if(original.getVersion()!=item.captureVersion())throw new IllegalArgumentException("来源版本已变化");
  var sourceData=json.readValue(original.getNormalizedData(),Map.class);
  var normalized=publicationData(sourceData);
  String description=publicationDescription(original.getDescription());
  normalized.put("description",description);
  var detailKeys=detailKeys(manifest);
  var capture=new ProductCapture(user.organizationId(),user.userId(),"commerce-"+execution+"-"+item.id()+"-"+variant,
   CommerceImageArchive.sha(json.writeValueAsBytes(manifest)),original.getSourcePlatform(),original.getSourceUrl(),original.getSourceShopId(),original.getSourceProductId(),
   variantTitle(original.getTitle(),variant),description,original.getCategoryName(),original.getBrandName(),original.getCurrency(),original.getPriceMin(),original.getPriceMax(),json.writeValueAsString(normalized),"{}");
  capture.assignModule(CommerceModule.FISSION);
  captures.insert(capture);
  // Reserve the gallery positions immediately after MAIN for generated details.
  // Shopee uses only the first nine gallery images; SKU color bindings use URLs.
  Map<String,String> skuImages=new HashMap<>();int position=1+detailKeys.size();boolean first=true;
  for(var entry:manifest){
   String front=(String)entry.get("frontKey");String url=addImage(capture,front,first?"MAIN":"VARIANT",first?0:position++,(String)entry.get("colorLabel"));first=false;
   if(entry.get("backKey") instanceof String back){
    addImage(capture,back,"GALLERY",position++,entry.get("colorLabel")+" 背面");
    String pair=archive.store(user.organizationId(),pair(bytes(user.organizationId(),front),bytes(user.organizationId(),back))).storageKey();
    url=addImage(capture,pair,"VARIANT",position++,entry.get("colorLabel")+" 正背面");
   }
   for(String side:List.of("left","right"))if(entry.get(side+"Key") instanceof String view)
    addImage(capture,view,"GALLERY",position++,entry.get("colorLabel")+(side.equals("left")?" 左侧":" 右侧"));
   for(Object sku:(List<?>)entry.get("skuKeys"))if(skuImages.put(skuImageKey(entry,(String)sku),url)!=null)throw new IllegalArgumentException("SKU 被分配到多个颜色");
  }
  for(int index=0;index<detailKeys.size();index++)addImage(capture,detailKeys.get(index),"DETAIL",index+1,"商品详情 "+(index+1));
  var plannedSkus=plannedSkus(detail.skus(),manifest,skuImages,variant);
  var prices=plannedSkus.stream().map(planned->planned.source().getPrice()).toList();
  if(prices.stream().anyMatch(Objects::isNull))
   throw new IllegalArgumentException("来源 SKU 售价缺失，不能生成商品价格区间");
  BigDecimal priceMin=prices.isEmpty()?capture.getPriceMin():prices.stream().min(BigDecimal::compareTo).orElseThrow();
  BigDecimal priceMax=prices.isEmpty()?capture.getPriceMax():prices.stream().max(BigDecimal::compareTo).orElseThrow();
  for(var planned:plannedSkus){
   var sku=planned.source();
   skus.insert(new ProductCaptureSku(user.organizationId(),capture.getId(),sku.getSkuKey(),sku.getExternalSkuId(),sku.getSellerSku(),planned.name(),sku.getPrice(),sku.getOriginalPrice(),sku.getStock(),planned.imageUrl(),"COMMERCE_GENERATED",planned.attributesJson(),"{}",planned.order()));
  }
  // Sizing evidence remains useful after changing the artwork. Include charts identified
  // during watermark detection, using source ownership to read protected watermark URLs.
  var detectedCharts=new HashSet<>(db.queryForList("SELECT DISTINCT image_id FROM product_watermark_checks WHERE organization_id=? AND capture_id=? AND status='READY' AND JSON_UNQUOTE(JSON_EXTRACT(detection_json,'$.imageType'))='SIZE_CHART'",
          String.class,user.organizationId(),original.getId()));
  for(var chart:sourceSizeCharts(detail,sourceData.get("sizeChartImageId"),detectedCharts)){
   var binary=imageDownloader.downloadProductImage(chart.getProcessedUrl(),chart);
   String chartKey=archive.store(user.organizationId(),binary.bytes()).storageKey();
   String chartUrl=PREFIX+chartKey;
   var copied=new ProductCaptureImage(user.organizationId(),capture.getId(),chartUrl+"?original","SIZE_CHART",chart.getAltText(),position++,binary.contentType(),json.writeValueAsString(Map.of("commerceStorageKey",chartKey)));
   copied.processed(chartUrl);images.insert(copied);
   if(chart.getId().equals(sourceData.get("sizeChartImageId")))normalized.put("sizeChartImageId",copied.getId());
  }
  normalized.put("imageCompleteness",Map.of("complete",true,"expectedCount",position,"capturedCount",position,"requiredSkuImageCount",manifest.size(),"coveredSkuImageCount",manifest.size(),"requiredDetailImageCount",detailKeys.size(),"coveredDetailImageCount",detailKeys.size(),"issues",List.of()));
  // This is a new product: source-page completeness (96 old styles in this case)
  // cannot describe the generated color/size matrix after style replacement.
  // Each generated print has its own color options; unrelated source-style
  // prices and inventory are never merged into one generated SKU.
  normalized.put("skuCompleteness",generatedSkuCompleteness(plannedSkus));
  capture.updateDraft(capture.getTitle(),description,capture.getCategoryName(),capture.getBrandName(),capture.getCurrency(),priceMin,priceMax,json.writeValueAsString(normalized));
  capture.imagesReady();captures.updateById(capture);
  service.approve(capture.getId(),user); // Data validation only; user's publish instruction supplies approval.
  db.update("UPDATE commerce_batch_publications SET capture_id=? WHERE organization_id=? AND execution_id=? AND item_id=? AND variant_index=?",capture.getId(),user.organizationId(),execution,item.id(),variant);
  return capture.getId();
 }
 static String variantTitle(String source,int variant){
  if(variant<1||variant>20)throw new IllegalArgumentException("裂变印花编号无效");
  // Prefix before destination title length adaptation, so each genuinely
  // different print remains distinguishable even when Shopee trims a long name.
  return "Graphic Design "+variant+" | "+Objects.toString(source,"").strip();
 }
 record PlannedSku(ProductCaptureSku source,String name,String attributesJson,String imageUrl,int order) {}
 static String skuImageKey(Map<String,Object> color,String key){
  return color.containsKey("colorHex")?Objects.toString(color.get("colorKey"))+":"+key:key;
 }
 Map<String,Object> generatedSkuCompleteness(List<PlannedSku> planned){
  int count=planned.size();
  int dimensions=planned.isEmpty()?0:
    json.readValue(planned.getFirst().attributesJson(),Map.class).size();
  return Map.of("expectedCount",count,"capturedCount",count,"complete",count>0,
    "source","COMMERCE_GENERATED","hasVariants",count>1,"variantDimensionCount",dimensions,"issues",List.of());
 }
 List<PlannedSku> plannedSkus(List<ProductCaptureSku> source,List<Map<String,Object>> manifest,Map<String,String> skuImages,int variant){
  if(variant<1||variant>20)throw new IllegalArgumentException("裂变印花编号无效");
  var byKey=new HashMap<String,ProductCaptureSku>();
  for(var sku:source)if(byKey.put(sku.getSkuKey(),sku)!=null)throw new IllegalArgumentException("来源 SKU 编号重复");
  var result=new ArrayList<PlannedSku>();
  var assigned=new HashSet<String>();
  var colorKeys=new HashSet<String>();
  boolean templatePalette=manifest.stream().anyMatch(c->c.containsKey("colorHex"));
  for(var color:manifest){
   String label=Objects.toString(color.get("colorLabel"),"").strip();
   if(label.isEmpty()||!(color.get("skuKeys") instanceof List<?> keys))throw new IllegalArgumentException("颜色分组缺少 SKU");
   if(templatePalette){
    String hex=Objects.toString(color.get("colorHex"),"");
    if(!hex.matches("#[0-9A-F]{6}")||!Objects.equals(color.get("colorKey"),"template-"+hex.substring(1).toLowerCase(Locale.ROOT))
      ||!colorKeys.add(color.get("colorKey").toString()))throw new IllegalArgumentException("模板配色清单无效");
   }
   var assignedToColor=new HashSet<String>();
   var grouped=new LinkedHashMap<String,List<ProductCaptureSku>>();
   var attributesByGroup=new HashMap<String,Map<String,String>>();
   for(var rawKey:keys){
    String key=Objects.toString(rawKey,""),image=skuImages.get(skuImageKey(color,key));
    var sku=byKey.get(key);
    if(sku==null||image==null||!assignedToColor.add(key)||!templatePalette&&assigned.contains(key))throw new IllegalArgumentException("来源 SKU 分组不完整或重复："+key);
    assigned.add(key);
    Map<String,Object> original=json.readValue(sku.getAttributesJson(),Map.class);
    var attributes=new LinkedHashMap<String,String>();
    String colorName=null;
    for(var entry:original.entrySet())if(CommerceSourceColorResolver.isColorDimension(entry.getKey())){
     colorName=entry.getKey();break;
    }
    if(colorName==null)colorName="Color";
    attributes.put(colorName,label+"-"+variant);
    for(var entry:original.entrySet())if(!CommerceSourceColorResolver.isColorDimension(entry.getKey()))
     attributes.put(entry.getKey(),Objects.toString(entry.getValue(),"").strip());
    String group=json.writeValueAsString(attributes);
    grouped.computeIfAbsent(group,ignored->new ArrayList<>()).add(sku);
    attributesByGroup.put(group,attributes);
   }
   var groups=new ArrayList<>(grouped.keySet());
   groups.sort(Comparator.comparingInt((String key)->sizeRank(attributesByGroup.get(key)))
     .thenComparing(key->key));
   for(var group:groups){
    var attrs=attributesByGroup.get(group);
    var sku=selectSourceSku(grouped.get(group),variant,label,attrs);
    String image=skuImages.get(skuImageKey(color,sku.getSkuKey()));
    if(templatePalette){
     String key="tpl-"+CommerceImageArchive.sha((color.get("colorKey")+":"+variant+":"+group).getBytes(java.nio.charset.StandardCharsets.UTF_8)).substring(0,32);
     // A configured POD color is a new variant; never reuse a competitor SKU identity.
     sku=new ProductCaptureSku(sku.getOrganizationId(),sku.getCaptureId(),key,null,key,label,
       sku.getPrice(),sku.getOriginalPrice(),sku.getStock(),image,"COMMERCE_GENERATED",group,"{}",result.size());
    }
    String size=attrs.entrySet().stream().filter(e->isSize(e.getKey())).map(Map.Entry::getValue).findFirst().orElse("");
    String colorName=attrs.entrySet().stream().filter(e->CommerceSourceColorResolver.isColorDimension(e.getKey()))
      .map(Map.Entry::getValue).findFirst().orElse(label);
    result.add(new PlannedSku(sku,colorName+(size.isBlank()?"":" / "+size),group,image,result.size()));
   }
  }
  if(assigned.size()!=byKey.size())throw new IllegalArgumentException("存在未分配颜色的来源 SKU");
  return List.copyOf(result);
 }
 private static boolean samePrice(java.math.BigDecimal a,java.math.BigDecimal b){
  return a==null?b==null:b!=null&&a.compareTo(b)==0;
 }
 /** The print index names the new color option. Prefer the matching source
  * style for its price and stock; never add the other old styles to this print. */
 private ProductCaptureSku selectSourceSku(List<ProductCaptureSku> candidates,int variant,String label,Map<String,String> attributes){
  int chosenRank=candidates.stream().mapToInt(this::styleRank).filter(rank->rank==variant).findFirst().orElse(
    candidates.stream().mapToInt(this::styleRank).filter(rank->rank==0).findFirst().orElse(
      candidates.stream().mapToInt(this::styleRank).min().orElseThrow()));
  var matches=candidates.stream().filter(sku->styleRank(sku)==chosenRank)
    .sorted(Comparator.comparingInt(ProductCaptureSku::getSortOrder).thenComparing(ProductCaptureSku::getSkuKey)).toList();
  var chosen=matches.getFirst();
  for(var other:matches)if(!samePrice(chosen.getPrice(),other.getPrice())
    ||!samePrice(chosen.getOriginalPrice(),other.getOriginalPrice())
    ||!Objects.equals(chosen.getStock(),other.getStock()))
   throw new IllegalArgumentException("同一来源款式的颜色尺码售价或库存不同，请先核对："+label+" / "+attributes);
  return chosen;
 }
 private int styleRank(ProductCaptureSku sku){
  Map<String,Object> attrs=json.readValue(sku.getAttributesJson(),Map.class);
  String color=attrs.entrySet().stream().filter(e->CommerceSourceColorResolver.isColorDimension(e.getKey()))
    .map(e->Objects.toString(e.getValue(),"")).findFirst().orElse("");
  var suffix=Pattern.compile("/\\s*([1-9][0-9]*)$").matcher(color);
  if(!suffix.find())return 0;
  try{return Integer.parseInt(suffix.group(1));}catch(NumberFormatException ignored){return Integer.MAX_VALUE;}
 }
 private static boolean isSize(String name){return Set.of("size","sizes","尺码","尺碼","尺寸").contains(name.strip().toLowerCase(Locale.ROOT));}
 private static int sizeRank(Map<String,String> attributes){
  String size=attributes.entrySet().stream().filter(e->isSize(e.getKey())).map(Map.Entry::getValue).findFirst().orElse("");
  var matcher=Pattern.compile("^(S|M|L|XL|XXL|XXXL|[2-9]XL)(?:\\b|\\()",
    Pattern.CASE_INSENSITIVE).matcher(size);
  if(!matcher.find())return 100;
  return switch(matcher.group(1).toUpperCase(Locale.ROOT)){
   case "S"->0;case "M"->1;case "L"->2;case "XL"->3;case "XXL","2XL"->4;case "XXXL","3XL"->5;
   default->6;
  };
 }
 private static List<String> detailKeys(List<Map<String,Object>> manifest){
  if(manifest.isEmpty())throw new IllegalArgumentException("发布素材缺少主图");
  var result=new ArrayList<String>();var seen=new HashSet<String>();
  for(int index=0;index<manifest.size();index++){
   Object value=manifest.get(index).get("detailKeys");
   if(value==null)continue;
   if(!(value instanceof List<?> keys))throw new IllegalArgumentException("发布详情图片清单无效");
   if(index>0&&!keys.isEmpty())throw new IllegalArgumentException("每款商品的详情图片只能打包一次");
   for(Object key:keys){
    if(!(key instanceof String text)||text.isBlank()||!seen.add(text))throw new IllegalArgumentException("发布详情图片缺失或重复");
    result.add(text);
   }
  }
  return List.copyOf(result);
 }
 static String publicationDescription(String source){
  if(source==null)return null;
  // Keep the original wording and HTML tables; old product photos and video embeds
  // cannot be matched to this new draft's generated image records.
  String result=MEDIA_CONTENT.matcher(source).replaceAll("");
  result=MEDIA_TAG.matcher(result).replaceAll("");
  var tags=HTML_TAG.matcher(result);var cleaned=new StringBuilder();
  while(tags.find())tags.appendReplacement(cleaned,java.util.regex.Matcher.quoteReplacement(BACKGROUND_MEDIA.matcher(tags.group()).replaceAll("")));
  tags.appendTail(cleaned);result=cleaned.toString();
  return EMPTY_MEDIA_LINK.matcher(result).replaceAll("");
 }
 static Map<String,Object> publicationData(Map<String,Object> source){
  var result=new LinkedHashMap<String,Object>(source);
  for(String field:List.of("videos","video","videoUrl","video_url","videoUrls","video_urls","videoInfo","video_info","videoList","video_list","mainVideo","main_video","images","imageUrls","image_urls","skus","sizeChartImageId"))result.remove(field);
  for(String field:List.of("description","productDescription","descriptionHtml","description_html"))if(result.get(field) instanceof String value)result.put(field,publicationDescription(value));
  return result;
 }
 static List<ProductCaptureImage> sourceSizeCharts(ProductCaptureService.CaptureDetail source,Object selectedId){
  return sourceSizeCharts(source,selectedId,Set.of());
 }
 static List<ProductCaptureImage> sourceSizeCharts(ProductCaptureService.CaptureDetail source,Object selectedId,Set<String> detectedIds){
  var result=new ArrayList<ProductCaptureImage>();var seen=new HashSet<String>();
  boolean selectedPresent=source.images().stream().anyMatch(image->image.getId().equals(selectedId));
  for(var image:source.images()){
   boolean selected=image.getId().equals(selectedId);
   boolean detected=detectedIds.contains(image.getId());
   if(selectedPresent&&!selected&&!detected)continue;
   String label=Objects.toString(image.getAltText(),"").trim();
   boolean chart=detected||"SIZE_CHART".equalsIgnoreCase(image.getRoleName())||(label.length()<=60&&SIZE_CHART_LABEL.matcher(label).matches());
   if(!selected&&!chart)continue;
   if(!source.capture().getOrganizationId().equals(image.getOrganizationId())||!source.capture().getId().equals(image.getCaptureId()))throw new IllegalArgumentException("尺码表图片不属于来源商品");
   if(!"PROCESSED".equals(image.getStatus())||image.getProcessedUrl()==null||image.getProcessedUrl().isBlank())throw new IllegalArgumentException("来源商品尺码表尚未处理完成");
   if(seen.add(image.getProcessedUrl()))result.add(image);
  }
  return result;
 }
 private String addImage(ProductCapture capture,String key,String role,int order,String label){
  String url=PREFIX+key;
  var image=new ProductCaptureImage(capture.getOrganizationId(),capture.getId(),url+"?original",role,label,order,"image/png",json.writeValueAsString(Map.of("commerceStorageKey",key)));
  image.processed(url);images.insert(image);return image.getOriginalUrl();
 }
 private byte[] bytes(String org,String key){return Base64.getDecoder().decode(archive.read(org,key).dataBase64());}
 static byte[] pair(byte[] front,byte[] back){
  try{
   var output=new java.awt.image.BufferedImage(1600,1000,java.awt.image.BufferedImage.TYPE_INT_RGB);var g=output.createGraphics();
   g.setColor(java.awt.Color.WHITE);g.fillRect(0,0,1600,1000);g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
   int x=0;for(byte[] bytes:List.of(front,back)){var image=javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes));if(image==null)throw new IllegalArgumentException("发布素材不是有效图片");double scale=Math.min(800.0/image.getWidth(),1000.0/image.getHeight());int w=(int)(image.getWidth()*scale),h=(int)(image.getHeight()*scale);g.drawImage(image,x+(800-w)/2,(1000-h)/2,w,h,null);x+=800;}
   g.dispose();var bytes=new java.io.ByteArrayOutputStream();javax.imageio.ImageIO.write(output,"png",bytes);return bytes.toByteArray();
  }catch(java.io.IOException e){throw new IllegalArgumentException("正背面 SKU 图片打包失败",e);}
 }
 public boolean owns(String org,String capture){return db.queryForObject("SELECT COUNT(*) FROM commerce_batch_publications WHERE organization_id=? AND capture_id=?",Integer.class,org,capture)>0;}
}
