package com.yingdao.aicommerce.product.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.yingdao.aicommerce.auth.PlatformPrincipal;
import com.yingdao.aicommerce.common.exception.BusinessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import javax.imageio.ImageIO;
import java.math.BigDecimal;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@Service
public class ProductCaptureTemplateService {
    public static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    private static final String BASE = "/api/v1/product-capture-templates";
    private final JdbcTemplate db;
    private final CommerceImageArchive archive;
    private final ObjectMapper json;
    public record Color(String id, String name, String hex, String colorCode,
                        @JsonInclude(JsonInclude.Include.NON_NULL) List<Size> sizes) {
        public Color(String id, String name, String hex, String colorCode) {
            this(id, name, hex, colorCode, null);
        }

        List<Size> effectiveSizes(List<Size> shared) {
            return sizes == null ? shared : sizes;
        }
    }
    public record Size(String id, String name, String sizeCode, BigDecimal chestCm, BigDecimal lengthCm,
                       BigDecimal shoulderCm, BigDecimal sleeveCm) {}
    public record Variant(String id, String name, String imageId, List<Color> colors, String styleCode,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Size> sizes,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ProductPrintListingProfile> listingProfiles,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> fixedAttributes,
                          @JsonInclude(JsonInclude.Include.NON_NULL) List<Size> masterSizes,
                          @JsonInclude(JsonInclude.Include.NON_NULL) List<Size> styleMasterSizes,
                          @JsonInclude(JsonInclude.Include.NON_NULL) String backImageId) {
        public Variant(String id, String name, String imageId, List<Color> colors, String styleCode,
                       List<Size> sizes, List<ProductPrintListingProfile> listingProfiles,
                       Map<String, String> fixedAttributes, List<Size> masterSizes, List<Size> styleMasterSizes) {
            this(id, name, imageId, colors, styleCode, sizes, listingProfiles, fixedAttributes, masterSizes, styleMasterSizes, null);
        }
        public Variant(String id, String name, String imageId, List<Color> colors, String styleCode,
                       List<Size> sizes, List<ProductPrintListingProfile> listingProfiles,
                       Map<String, String> fixedAttributes, List<Size> masterSizes) {
            this(id, name, imageId, colors, styleCode, sizes, listingProfiles, fixedAttributes, masterSizes, null);
        }
        public Variant(String id, String name, String imageId, List<Color> colors, String styleCode,
                       List<Size> sizes, List<ProductPrintListingProfile> listingProfiles, Map<String, String> fixedAttributes) {
            this(id, name, imageId, colors, styleCode, sizes, listingProfiles, fixedAttributes, null);
        }
        public Variant(String id, String name, String imageId, List<Color> colors, String styleCode,
                       List<Size> sizes, List<ProductPrintListingProfile> listingProfiles) {
            this(id, name, imageId, colors, styleCode, sizes, listingProfiles, null);
        }
        public Variant(String id, String name, String imageId, List<Color> colors, String styleCode, List<Size> sizes) {
            this(id, name, imageId, colors, styleCode, sizes, null);
        }
        public Variant(String id, String name, String imageId, List<Color> colors, String styleCode) {
            this(id, name, imageId, colors, styleCode, List.of());
        }
    }
    public record Save(long version, String name, String description, List<Variant> variants, boolean draft,
                       List<String> removedVariantIds, Map<String, String> fixedAttributes, List<Size> masterSizes) {
        public Save(long version, String name, String description, List<Variant> variants, boolean draft,
                    List<String> removedVariantIds, Map<String, String> fixedAttributes) {
            this(version, name, description, variants, draft, removedVariantIds, fixedAttributes, null);
        }
        public Save(long version, String name, String description, List<Variant> variants, boolean draft,
                    List<String> removedVariantIds) {
            this(version, name, description, variants, draft, removedVariantIds, null);
        }
        public Save(long version, String name, String description, List<Variant> variants, boolean draft) {
            this(version, name, description, variants, draft, List.of());
        }
        public Save(long version, String name, String description, List<Variant> variants) {
            this(version, name, description, variants, false);
        }
    }
    private record Draft(String name, String description, List<Variant> variants) {}
    public record Image(String id, String imageUrl, String filename, String mimeType, int width, int height) {}
    public record VariantView(String id, String name, String imageId, String image, String filename,
                              List<Color> colors, String styleCode, List<Size> sizes,
                              List<ProductPrintListingProfile> listingProfiles,
                              @JsonInclude(JsonInclude.Include.NON_NULL) List<Size> styleMasterSizes,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String backImageId,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String backImage,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String backFilename) {
        public VariantView(String id, String name, String imageId, String image, String filename, List<Color> colors,
                           String styleCode, List<Size> sizes, List<ProductPrintListingProfile> listingProfiles, List<Size> styleMasterSizes) {
            this(id, name, imageId, image, filename, colors, styleCode, sizes, listingProfiles, styleMasterSizes, null, null, null);
        }
        public VariantView(String id, String name, String imageId, String image, String filename,
                           List<Color> colors, String styleCode, List<Size> sizes, List<ProductPrintListingProfile> listingProfiles) {
            this(id, name, imageId, image, filename, colors, styleCode, sizes, listingProfiles, null);
        }
        public VariantView(String id, String name, String imageId, String image, String filename,
                           List<Color> colors, String styleCode, List<Size> sizes) {
            this(id, name, imageId, image, filename, colors, styleCode, sizes, List.of());
        }
    }
    public record View(String id, long version, String name, String description, List<VariantView> variants,
                       boolean draft, Map<String, String> fixedAttributes, List<Size> masterSizes) {
        public View(String id, long version, String name, String description, List<VariantView> variants,
                    boolean draft, Map<String, String> fixedAttributes) {
            this(id, version, name, description, variants, draft, fixedAttributes, List.of());
        }
        public View(String id, long version, String name, String description, List<VariantView> variants, boolean draft) {
            this(id, version, name, description, variants, draft, Map.of());
        }
    }
    public record Page(List<View> items, long total, int offset, int limit) {}

    public ProductCaptureTemplateService(JdbcTemplate db, CommerceImageArchive archive, ObjectMapper json) {
        this.db = db; this.archive = archive; this.json = json;
    }
    public static void access(PlatformPrincipal user, boolean edit) {
        if (user == null) throw fail(HttpStatus.UNAUTHORIZED, "请先登录");
        if (user.organizationId() == null || user.organizationId().isBlank() ||
                (edit ? !user.permissionCodes().contains("product:edit") : user.permissionCodes().stream().noneMatch(
                        Set.of("product:view", "product:edit", "product:publish", "product:collect")::contains)))
            throw fail(HttpStatus.FORBIDDEN, "没有采集模板权限");
    }
    public Page list(int offset, int limit, PlatformPrincipal user) {
        return list(offset, limit, false, user);
    }
    public Page list(int offset, int limit, boolean readyOnly, PlatformPrincipal user) {
        access(user, false);
        if (offset < 0 || limit < 1 || limit > 100) throw bad("分页参数无效");
        String scope = " FROM product_capture_templates WHERE organization_id=?"
                + (readyOnly ? " AND JSON_LENGTH(content_json)>0" : "");
        Long total = db.queryForObject("SELECT COUNT(*)" + scope, Long.class, user.organizationId());
        var rows = db.queryForList("SELECT *" + scope + " ORDER BY updated_at DESC,id LIMIT ? OFFSET ?",
                user.organizationId(), limit, offset);
        return new Page(rows.stream().map(r -> view(r, user.organizationId(), readyOnly)).toList(),
                total == null ? 0 : total, offset, limit);
    }
    public View get(String id, PlatformPrincipal user) {
        access(user, false); uuid(id);
        return view(row(id, user.organizationId()), user.organizationId(), false);
    }
    View requirePrintBase(String id, PlatformPrincipal user) {
        access(user, false);
        uuid(id);
        var saved = row(id, user.organizationId());
        var published = view(saved, user.organizationId(), true);
        var base = published.variants().isEmpty() ? view(saved, user.organizationId(), false) : published;
        if (base.variants().stream().noneMatch(variant -> variant.imageId() != null))
            throw bad("请先为采集模板保存款式底图");
        return base;
    }

    VariantView printStyle(String id, String organization) {
        return view(row(id, organization), organization, false).variants().stream().findFirst().orElse(null);
    }

    String blankStyleSource(String templateId, String org, VariantView selected, String frozenImageId) {
        String imageId = frozenImageId;
        if (imageId.isBlank() && selected != null) {
            // Legacy captures did not store their base image ID. Match the saved style, even after reordering.
            var variants = json.readValue(row(templateId, org).get("content_json").toString(), new TypeReference<List<Variant>>() {});
            imageId = variants.stream().filter(v -> Objects.equals(v.id(), selected.id())
                            && Objects.equals(v.styleCode(), selected.styleCode()))
                    .map(Variant::imageId).filter(Objects::nonNull).findFirst().orElse("");
        }
        if (imageId.isBlank()) throw bad("缺少所选版型的款式底图，请重新确认套版后再制作背面图");
        return (String) imageRow(imageId, org).get("storage_key");
    }

    /** An absent scope selects the existing enterprise configuration. A style scope must exist in this enterprise. */
    public String settingsScope(String id, PlatformPrincipal user, boolean edit) {
        if (id == null) return "";
        access(user, edit);
        uuid(id);
        return (String) row(id, user.organizationId()).get("id");
    }
    @Transactional
    public View save(String id, Save input, PlatformPrincipal user) {
        access(user, true); uuid(id);
        Save value = normalize(preserveUnspecifiedFields(id, input, user));
        // Only ledger-owned image ids are accepted. Never accept URLs, storage keys or organization ids from a client.
        for (Variant variant : value.variants()) {
            if (variant.imageId() != null) imageRow(variant.imageId(), user.organizationId());
            if (variant.backImageId() != null) imageRow(variant.backImageId(), user.organizationId());
        }
        String draft = value.draft() ? json.writeValueAsString(new Draft(value.name(), value.description(), value.variants())) : null;
        String content = draft == null ? json.writeValueAsString(value.variants()) : "[]";
        String fingerprint = draft == null
                ? sha(json.writeValueAsBytes(List.of(value.name(), value.description(), value.variants())))
                : sha(draft.getBytes(StandardCharsets.UTF_8));
        int changed;
        if (value.version() == 0) {
            try {
                changed = db.update("""
                        INSERT INTO product_capture_templates(organization_id,id,name,description,content_json,draft_json,version,fingerprint,created_by,updated_by,created_at,updated_at)
                        VALUES(?,?,?,?,?,?,1,?,?,?,NOW(6),NOW(6))
                        """, user.organizationId(), id, value.name(), value.description(), content, draft,
                        fingerprint, user.userId(), user.userId());
            } catch (DuplicateKeyException duplicate) { changed = 0; }
        } else if (draft != null) {
            changed = db.update("""
                    UPDATE product_capture_templates SET draft_json=?,fingerprint=?,version=version+1,updated_by=?,updated_at=NOW(6)
                    WHERE organization_id=? AND id=? AND version=?
                    """, draft, fingerprint, user.userId(), user.organizationId(), id, value.version());
        } else {
            changed = db.update("""
                    UPDATE product_capture_templates SET name=?,description=?,content_json=?,draft_json=NULL,
                        fingerprint=?,version=version+1,updated_by=?,updated_at=NOW(6)
                    WHERE organization_id=? AND id=? AND version=?
                    """, value.name(), value.description(), content, fingerprint, user.userId(), user.organizationId(), id, value.version());
        }
        var rows = db.queryForList("SELECT * FROM product_capture_templates WHERE organization_id=? AND id=?", user.organizationId(), id);
        if (rows.isEmpty()) throw missing();
        var saved = rows.getFirst();
        // A lost response may be retried; an identical request is safe, a stale different edit is not.
        if (changed == 0 && !fingerprint.equals(saved.get("fingerprint")))
            throw fail(HttpStatus.CONFLICT, "模板已被修改，请重新打开后再保存");
        return view(saved, user.organizationId(), false);
    }
    private Save preserveUnspecifiedFields(String id, Save input, PlatformPrincipal user) {
        if (input == null || input.version() <= 0 || input.variants() == null) return input;
        var saved = row(id, user.organizationId());
        List<Variant> stored = saved.get("draft_json") == null
                ? json.readValue(saved.get("content_json").toString(), new TypeReference<>() {})
                : json.readValue(saved.get("draft_json").toString(), Draft.class).variants();
        // Older editors can submit just the first style. Require the removed ids for intentional deletions.
        if (stored.size() > 1) {
            var retained = new HashSet<String>();
            input.variants().stream().filter(Objects::nonNull).forEach(v -> retained.add(v.id()));
            var removed = input.removedVariantIds() == null ? List.<String>of() : input.removedVariantIds();
            if (stored.stream().anyMatch(v -> !retained.contains(v.id()) && !removed.contains(v.id())))
                throw fail(HttpStatus.CONFLICT, "模板包含其他版型，请刷新页面后再保存");
        }
        var fixed = input.fixedAttributes();
        var previousFixed = stored.isEmpty() ? null : stored.getFirst().fixedAttributes();
        if (fixed == null) {
            fixed = previousFixed;
        } else if (!fixed.containsKey("material") && previousFixed != null && previousFixed.containsKey("material")) {
            fixed = new HashMap<>(fixed);
            fixed.put("material", previousFixed.get("material"));
        }
        var byId = new HashMap<String, Variant>();
        stored.forEach(v -> byId.put(v.id(), v));
        var merged = input.variants().stream().map(v -> {
            if (v == null || !hasUnspecifiedFields(v)) return v;
            Variant previous = byId.get(v.id());
            return previous == null ? v : preserveVariantFields(v, previous);
        }).toList();
        var master = input.masterSizes();
        if (master == null) master = ProductTemplateMasterSizes.resolve(stored);
        return new Save(input.version(), input.name(), input.description(), merged, input.draft(), input.removedVariantIds(), fixed, master);
    }

    private static boolean hasUnspecifiedFields(Variant v) {
        return v != null && (v.backImageId() == null || v.styleMasterSizes() == null || v.sizes() == null || v.listingProfiles() == null ||
                (v.colors() != null && v.colors().stream().anyMatch(c -> c != null && c.sizes() == null)) ||
                v.listingProfiles().stream().anyMatch(p -> p != null && p.material() == null));
    }

    private static Variant preserveVariantFields(Variant variant, Variant stored) {
        var profiles = variant.listingProfiles();
        List<Color> colors = variant.colors();
        if (colors != null && stored.colors() != null) {
            var storedSizes = new java.util.HashMap<String, List<Size>>();
            for (var color : stored.colors()) {
                if (color.sizes() != null) storedSizes.put(color.id(), color.sizes());
            }
            colors = colors.stream().map(color -> color != null && color.sizes() == null
                    ? new Color(color.id(), color.name(), color.hex(), color.colorCode(), storedSizes.get(color.id()))
                    : color).toList();
        }
        if (profiles != null && stored.listingProfiles() != null) {
            var storedMaterials = new java.util.HashMap<String, String>();
            for (var profile : stored.listingProfiles()) {
                storedMaterials.put(profile.platform() + ":" + profile.region(), profile.material());
            }
            profiles = profiles.stream().map(p -> p != null && p.material() == null
                    ? p.withMaterial(storedMaterials.get(p.platform() + ":" + p.region())) : p).toList();
        }
        return new Variant(variant.id(), variant.name(), variant.imageId(),
                colors, variant.styleCode(),
                variant.sizes() == null ? stored.sizes() : variant.sizes(),
                profiles == null ? stored.listingProfiles() : profiles, null, null,
                variant.styleMasterSizes() == null ? stored.styleMasterSizes() : variant.styleMasterSizes(),
                variant.backImageId() == null ? stored.backImageId() : variant.backImageId());
    }

    public Image upload(MultipartFile file, PlatformPrincipal user) {
        access(user, true);
        if (!archive.usesOss()) throw fail(HttpStatus.SERVICE_UNAVAILABLE, "OSS 未配置，无法上传图片");
        if (file == null || file.isEmpty() || file.getSize() > MAX_IMAGE_BYTES) throw bad("图片须为 8 MiB 以内的 PNG、JPG 或 WebP");
        byte[] bytes;
        int[] size;
        try { bytes = file.getBytes(); size = dimensions(bytes); }
        catch (BusinessException invalid) { throw invalid; }
        catch (Exception invalid) { throw bad("图片内容无效，请更换图片"); }
        CommerceImageArchive.Archived stored;
        try { stored = archive.store(user.organizationId(), bytes); }
        catch (RuntimeException unavailable) { throw fail(HttpStatus.SERVICE_UNAVAILABLE, "OSS 上传失败，请重试"); }
        String id = UUID.nameUUIDFromBytes(stored.storageKey().getBytes(StandardCharsets.UTF_8)).toString();
        String filename = Objects.toString(file.getOriginalFilename(), "image").replace('\\', '/');
        filename = filename.substring(filename.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}]", "");
        if (filename.isBlank()) filename = "image";
        filename = filename.substring(0, Math.min(180, filename.length()));
        db.update("""
                INSERT IGNORE INTO product_capture_template_images(organization_id,id,created_by,storage_key,file_name,mime_type,byte_length,width,height,created_at)
                VALUES(?,?,?,?,?,?,?,?,?,NOW(6))
                """, user.organizationId(), id, user.userId(), stored.storageKey(), filename, stored.mimeType(), stored.byteLength(), size[0], size[1]);
        return imageView(imageRow(id, user.organizationId()));
    }
    public CommerceDesignImageGateway.Reference image(String id, PlatformPrincipal user) {
        access(user, false); uuid(id);
        var image = imageRow(id, user.organizationId());
        if (!archive.usesOss()) throw fail(HttpStatus.SERVICE_UNAVAILABLE, "OSS 暂不可用");
        try { return archive.read(user.organizationId(), (String) image.get("storage_key")); }
        catch (RuntimeException unavailable) { throw fail(HttpStatus.SERVICE_UNAVAILABLE, "图片读取失败，请重试"); }
    }
    static Save normalize(Save input) {
        if (input == null || input.version() < 0) throw bad("模板版本无效");
        boolean required = !input.draft();
        String name = text(input.name(), 50, required, "模板名称");
        String description = text(input.description(), 160, false, "模板说明");
        if (input.variants() == null || input.variants().isEmpty() || input.variants().size() > 30)
            throw bad("每个模板支持 1 至 30 个版型");
        var fixed = ProductPrintListingProfile.normalizeFixedAttributes(input.fixedAttributes());
        // Once every style owns its chart, the legacy editor snapshot can still contain unfinished draft rows.
        boolean usesLegacyMaster = input.variants().stream().anyMatch(v -> v != null && v.styleMasterSizes() == null);
        var master = input.masterSizes() == null ? null : normalizeSizes(input.masterSizes(), required && usesLegacyMaster, true);
        Set<String> variantIds = new HashSet<>(), styleCodes = new HashSet<>(), styleNames = new HashSet<>();
        List<Variant> variants = new ArrayList<>();
        for (Variant v : input.variants()) {
            if (v == null) throw bad("版式无效");
            uuid(v.id());
            String imageId = Objects.toString(v.imageId(), "").trim();
            if (required || !imageId.isEmpty()) uuid(imageId);
            String backImageId = Objects.toString(v.backImageId(), "").trim();
            if (!backImageId.isEmpty()) uuid(backImageId);
            if (!variantIds.add(v.id())) throw bad("版式编号重复");
            String variantName = text(v.name(), 40, required, "款式名称");
            String styleCode = text(v.styleCode(), 3, false, "款式编码").toUpperCase(Locale.ROOT);
            if (required && !styleCode.matches("[A-Z][0-9]{2}")) throw bad("款式编码请输入一个英文字母和两位数字，例如 A01");
            if (required && !styleCodes.add(styleCode)) throw bad("同一模板的版型编码不能重复");
            if (required && !styleNames.add(variantName.toUpperCase(Locale.ROOT))) throw bad("同一模板的版型名称不能重复");
            if (v.colors() == null || (required && v.colors().isEmpty()) || v.colors().size() > 30) throw bad("每个版式支持 1 至 30 个颜色");
            Set<String> colorIds = new HashSet<>(), colorCodes = new HashSet<>(); List<Color> colors = new ArrayList<>();
            for (Color c : v.colors()) {
                if (c == null) throw bad("颜色无效");
                uuid(c.id());
                if (!colorIds.add(c.id())) throw bad("颜色编号重复");
                String colorName = text(c.name(), 24, required, "颜色名称");
                String colorCode = text(c.colorCode(), 16, false, "颜色编码").toUpperCase(Locale.ROOT);
                if (required && !colorCode.matches("[A-Z0-9]{1,16}")) throw bad("颜色编码请输入 1 至 16 位英文字母或数字");
                if (required && !colorCodes.add(colorCode)) throw bad("同一款式的颜色编码不能重复");
                String hex = text(c.hex(), 7, false, "颜色色值").toUpperCase(Locale.ROOT);
                if (hex.matches("#[A-F0-9]{3}")) hex = "#" + hex.charAt(1) + hex.charAt(1) + hex.charAt(2) + hex.charAt(2) + hex.charAt(3) + hex.charAt(3);
                if (required && !hex.matches("#[A-F0-9]{6}")) throw bad("颜色须为有效的 HEX 色值");
                colors.add(new Color(c.id(), colorName, hex, colorCode,
                        c.sizes() == null ? null : normalizeSizes(c.sizes(), required)));
            }
            var profiles = ProductPrintListingProfile.normalize(v.listingProfiles());
            if (fixed.containsKey("material"))
                profiles = profiles.stream().map(profile -> profile.withMaterial("")).toList();
            if (!variants.isEmpty() && !profiles.isEmpty() && !profiles.equals(variants.getFirst().listingProfiles()))
                throw bad("同一模板的版型共用上架资料，请在模板顶部填写");
            variants.add(new Variant(v.id(), variantName, imageId.isEmpty() ? null : imageId, List.copyOf(colors), styleCode,
                    normalizeSizes(v.sizes(), required), variants.isEmpty() ? profiles : List.of(),
                    variants.isEmpty() ? fixed : null, variants.isEmpty() ? master : null,
                    v.styleMasterSizes() == null ? null : normalizeSizes(v.styleMasterSizes(), required, true),
                    backImageId.isEmpty() ? null : backImageId));
        }
        return new Save(input.version(), name, description, List.copyOf(variants), input.draft(), input.removedVariantIds(), fixed, master);
    }
    static List<Size> normalizeSizes(List<Size> sizes, boolean required) {
        return normalizeSizes(sizes, required, false);
    }

    private static List<Size> normalizeSizes(List<Size> sizes, boolean required, boolean master) {
        if (sizes == null || sizes.isEmpty()) return List.of();
        // An older template can contain one shared chart and 30 color charts for each of its 30 styles.
        if (master && sizes.size() > 30 * 31 * 30) throw bad("全局尺码数量过多");
        if (!master && sizes.size() > 30) throw bad("每组尺码最多配置 30 个");
        var ids = new HashSet<String>();
        var names = new HashSet<String>();
        var codes = new HashSet<String>();
        var result = new ArrayList<Size>();
        for (Size size : sizes) {
            if (size == null) throw bad("尺码信息无效");
            uuid(size.id());
            if (!ids.add(size.id())) throw bad("尺码编号重复");
            String name = text(size.name(), 24, required, "尺码名称");
            if (name.chars().anyMatch(Character::isISOControl)) throw bad("尺码名称须填写在一行内");
            String code = text(size.sizeCode(), 16, false, "尺码编码").toUpperCase(Locale.ROOT);
            if (required && code.isEmpty() && name.matches("[A-Za-z0-9]{1,16}")) code = name.toUpperCase(Locale.ROOT);
            if (required && !code.matches("[A-Z0-9]{1,16}")) throw bad("尺码编码请输入 1 至 16 位英文字母或数字");
            if (required && (!names.add(name.toUpperCase(Locale.ROOT)) || !codes.add(code))) {
                throw bad("同一组尺码的名称和编码不能重复");
            }
            result.add(new Size(size.id(), name, code, measurement(size.chestCm()), measurement(size.lengthCm()),
                    measurement(size.shoulderCm()), measurement(size.sleeveCm())));
        }
        return List.copyOf(result);
    }

    private static BigDecimal measurement(BigDecimal cm) {
        if (cm == null) return null;
        if (cm.signum() <= 0 || cm.compareTo(BigDecimal.valueOf(999)) > 0 || cm.stripTrailingZeros().scale() > 2) {
            throw bad("尺码尺寸须大于 0 且不超过 999 cm，最多两位小数");
        }
        return cm.stripTrailingZeros();
    }

    private View view(Map<String, Object> row, String org, boolean readyOnly) {
        Draft draft = !readyOnly && row.get("draft_json") != null
                ? json.readValue(row.get("draft_json").toString(), Draft.class) : null;
        List<Variant> variants = draft != null ? draft.variants()
                : json.readValue(row.get("content_json").toString(), new TypeReference<List<Variant>>() {});
        var masterSizes = ProductTemplateMasterSizes.resolve(variants);
        var result = variants.stream().map(v -> {
            Image image = v.imageId() == null ? null : imageView(imageRow(v.imageId(), org));
            Image back = v.backImageId() == null ? null : imageView(imageRow(v.backImageId(), org));
            return new VariantView(v.id(), v.name(), v.imageId(), image == null ? null : image.imageUrl(),
                    image == null ? null : image.filename(), v.colors(), v.styleCode(), v.sizes() == null ? List.of() : v.sizes(),
                    v.listingProfiles() == null ? List.of() : v.listingProfiles(),
                    v.styleMasterSizes() == null ? masterSizes : v.styleMasterSizes(), v.backImageId(),
                    back == null ? null : back.imageUrl(), back == null ? null : back.filename());
        }).toList();
        return new View((String) row.get("id"), ((Number) row.get("version")).longValue(),
                draft == null ? (String) row.get("name") : draft.name(),
                draft == null ? (String) row.get("description") : draft.description(), result, draft != null,
                variants.isEmpty() || variants.getFirst().fixedAttributes() == null ? Map.of() : variants.getFirst().fixedAttributes(),
                masterSizes);
    }
    private Image imageView(Map<String, Object> row) {
        String id = (String) row.get("id");
        return new Image(id, BASE + "/images/" + id, (String) row.get("file_name"), (String) row.get("mime_type"),
                ((Number) row.get("width")).intValue(), ((Number) row.get("height")).intValue());
    }
    private Map<String, Object> row(String id, String org) {
        var rows = db.queryForList("SELECT * FROM product_capture_templates WHERE organization_id=? AND id=?", org, id);
        if (rows.isEmpty()) throw missing(); return rows.getFirst();
    }
    private Map<String, Object> imageRow(String id, String org) {
        var rows = db.queryForList("SELECT * FROM product_capture_template_images WHERE organization_id=? AND id=?", org, id);
        if (rows.isEmpty()) throw fail(HttpStatus.NOT_FOUND, "版式图片不存在"); return rows.getFirst();
    }
    static int[] dimensions(byte[] bytes) throws java.io.IOException {
        if (bytes.length < 12 || bytes.length > MAX_IMAGE_BYTES) throw bad("图片大小无效");
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw bad("仅支持有效的 PNG、JPG 或 WebP 图片");
            var reader = readers.next();
            try {
                reader.setInput(input);
                if (!Set.of("PNG", "JPEG", "JPG", "WEBP").contains(reader.getFormatName().toUpperCase(Locale.ROOT))) throw bad("图片格式不支持");
                int w = reader.getWidth(0), h = reader.getHeight(0);
                if (w < 128 || h < 128 || (long) w * h > 40_000_000) throw bad("图片至少 128 像素且不超过 4000 万像素");
                if (reader.read(0) == null) throw bad("图片内容不完整");
                return new int[]{w, h};
            } finally { reader.dispose(); }
        }
    }
    private static void uuid(String id) {
        if (id == null || !id.matches("[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}")) throw bad("编号无效");
    }
    private static String text(String input, int max, boolean required, String label) {
        String value = Objects.toString(input, "").trim();
        if (value.length() > max || required && value.isEmpty()) throw bad(label + "须为" + (required ? "1" : "0") + "至" + max + "字");
        return value;
    }
    private static String sha(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
    private static BusinessException missing() { return fail(HttpStatus.NOT_FOUND, "模板不存在"); }
    private static BusinessException bad(String message) { return fail(HttpStatus.BAD_REQUEST, message); }
    private static BusinessException fail(HttpStatus status, String message) { return new BusinessException(status, message); }
}
