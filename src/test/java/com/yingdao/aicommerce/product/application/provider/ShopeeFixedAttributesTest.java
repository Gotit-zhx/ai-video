package com.yingdao.aicommerce.product.application.provider;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class ShopeeFixedAttributesTest {
    private static Map<String,Object> option(int id, String label) {
        return Map.of("name", label, "value_id", id);
    }

    private static Map<String,Object> property(int id, String name, boolean mandatory, List<?> options) {
        return Map.of("name", name, "attribute_id", id, "mandatory", mandatory, "attribute_value_list", options);
    }

    private static Map<String,Object> selection(int attributeId, int id, String name) {
        return Map.of("attribute_id", attributeId, "attribute_value_list", List.of(Map.of("value_id", id, "original_value_name", name)));
    }

    private static List<?> fixed(List<?> definitions, List<?> existing, Map<String,?> profile) {
        return ShopeeFixedAttributes.resolve(definitions, existing, Map.of("printListingProfile", profile),
                (current, missing) -> { throw new AssertionError("Unexpected AI request " + missing); });
    }

    @Test void allFifteenFieldsResolveOnceToTheirOwnCategoryAttributeId() {
        var names = Map.ofEntries(Map.entry("material","Material"), Map.entry("fit","Fit"),
                Map.entry("pattern","Pattern"), Map.entry("sleeveType","Sleeve Type"),
                Map.entry("style","Style"), Map.entry("neckline","Neckline"),
                Map.entry("sizeType","Size Type"), Map.entry("careInstructions","Care Instructions"),
                Map.entry("season","Season"), Map.entry("quantityPerPack","Quantity per Pack"),
                Map.entry("garmentLength","Garment Length"), Map.entry("occasion","Occasion"),
                Map.entry("sleeveLength","Sleeve Length"), Map.entry("design","Design"),
                Map.entry("design2","Embellishment"));
        var configured = new LinkedHashMap<String,String>();
        var properties = new ArrayList<Map<String,Object>>();
        var expected = new ArrayList<Map<String,Object>>();
        for (var entry : names.entrySet()) {
            int id = properties.size() + 1;
            var option = "Official choice " + id;
            configured.put(entry.getKey(), option);
            properties.add(property(id, entry.getValue(), true, List.of(option(id + 100, option))));
            expected.add(selection(id, id + 100, option));
        }
        assertThat(fixed(properties,List.of(),Map.of("fixedAttributes",configured)))
                .usingRecursiveComparison().ignoringCollectionOrder().isEqualTo(expected);
    }

    @Test void fixedAttributesReplaceLegacyIdsAndDropOptionalManagedFieldsWithoutValues() {
        var roots = List.of(property(1,"Material",true,List.of(option(1,"Cotton Blend"), option(2,"Blended Fabric"))),
                property(2,"Neckline",false,List.of(option(3,"Round Neck"))),
                property(3,"Season",false,List.of(option(4,"Summer"))),
                property(4,"Country of Origin",false,List.of(option(5,"China"))));
        var existing = List.of(selection(1,1,"Cotton Blend"),selection(2,3,"Round Neck"),selection(4,5,"China"));
        var result = fixed(roots,existing,Map.of("fixedAttributes",Map.of("material","混纺","season","Summer")));
        assertThat(result).usingRecursiveComparison().ignoringCollectionOrder().isEqualTo(
                List.of(selection(1,2,"Blended Fabric"),selection(3,4,"Summer"),selection(4,5,"China")));
    }

    @Test void missingMandatoryManagedFieldCannotBeInferredOrTakenFromAnOldId() {
        var roots = List.of(property(1,"Material",true,List.of(option(1,"Cotton"))));
        assertThatThrownBy(() -> fixed(roots,List.of(selection(1,1,"Cotton")),Map.of("fixedAttributes",Map.of())))
                .hasMessageContaining("材质").hasMessageContaining("模板");
        assertThat(fixed(roots,List.of(),Map.of("fixedAttributes",Map.of(),"material","棉")))
                .isEqualTo(List.of(selection(1,1,"Cotton")));
        assertThatThrownBy(() -> fixed(roots,List.of(selection(1,1,"Cotton")),
                Map.of("fixedAttributes",Map.of("material",""),"material","棉")))
                .hasMessageContaining("材质").hasMessageContaining("模板");
    }

    @Test void onlyActuallySelectedOfficialOptionsActivateChildren() {
        var design = property(2,"Design",true,List.of(option(8,"Printed")));
        var parent = property(1,"Style",true,List.of(Map.of("value_id",3,"name","Casual","child_attribute_list",List.of(design)),
                option(4,"Formal")));
        var existing = List.of(selection(2,8,"Printed"));
        assertThat(fixed(List.of(parent),existing,Map.of("fixedAttributes",Map.of("style","Formal"))))
                .isEqualTo(List.of(selection(1,4,"Formal")));
        assertThat(fixed(List.of(parent),List.of(),Map.of("fixedAttributes",Map.of("style","Casual","design","Printed"))))
                .isEqualTo(List.of(selection(1,3,"Casual"),selection(2,8,"Printed")));
        assertThatThrownBy(() -> fixed(List.of(parent),existing,Map.of("fixedAttributes",Map.of("style","Formal","design","Printed"))))
                .hasMessageContaining("设计");
        assertThatThrownBy(() -> fixed(List.of(parent),existing,Map.of("fixedAttributes",Map.of("style","Casual"))))
                .hasMessageContaining("设计");
    }

    @Test void parentOutsideTheManagedGroupCanActivateARequiredFixedChild() {
        var child = property(2,"Season",true,List.of(option(8,"Summer")));
        var parent = property(1,"Product family",true,List.of(Map.of("value_id",3,"name","Apparel","child_attribute_list",List.of(child))));
        var result = ShopeeFixedAttributes.resolve(List.of(parent),List.of(),
                Map.of("printListingProfile",Map.of("fixedAttributes",Map.of("season","Summer"))),
                (current, missing) -> {
                    assertThat(missing).isEqualTo(List.of(parent));
                    return List.of(selection(1,3,"Apparel"));
                });
        assertThat(result).isEqualTo(List.of(selection(1,3,"Apparel"),selection(2,8,"Summer")));
    }

    @Test void closedDropdownNeverInventsAnOptionAndDuplicateRealOptionsAreAmbiguous() {
        for (var options : List.of(List.of(option(1,"Cotton Blend")), List.of(option(1,"Blend"),option(2,"Mixed Fibers")))) {
            var roots = List.of(property(1,"Material",false,options));
            assertThatThrownBy(() -> fixed(roots,List.of(),Map.of("fixedAttributes",Map.of("material","混纺"))))
                    .hasMessageContaining("混纺");
        }
    }

    @Test void anExactOfficialMaterialTakesPrecedenceOverTranslatedSynonyms() {
        var roots = List.of(property(1,"Material",false,List.of(option(1,"Blended Fabric"),option(2,"Mixed Fibers"))));
        assertThat(fixed(roots,List.of(),Map.of("fixedAttributes",Map.of("material","Mixed Fibers"))))
                .isEqualTo(List.of(selection(1,2,"Mixed Fibers")));
    }

    @Test void anOfficialTranslationSelectsTheOriginalIdAndName() {
        var option = Map.of("name","High-Low","value_id",5,
                "multi_lang",List.of(Map.of("language","zh-Hans","value","前短后长")));
        assertThat(fixed(List.of(property(1,"Design",false,List.of(option))),List.of(),
                Map.of("fixedAttributes",Map.of("design","前短后长")))).isEqualTo(List.of(selection(1,5,"High-Low")));
    }

    @Test void customQuantitiesRequireAnAllowedInputTypeAndValidNumber() {
        var quantity = Map.of("attribute_id",10,"name","Quantity per Pack","attribute_info",
                Map.of("input_type",3,"input_validation_type",1,"format_type",1));
        assertThat(fixed(List.of(quantity),List.of(),Map.of("fixedAttributes",Map.of("quantityPerPack","2"))))
                .isEqualTo(List.of(selection(10,0,"2")));
        assertThatThrownBy(() -> fixed(List.of(quantity),List.of(),Map.of("fixedAttributes",Map.of("quantityPerPack","two"))))
                .hasMessageContaining("每包数量");
        var length = Map.of("attribute_id",11,"name","Garment Length","attribute_info",
                Map.of("input_type",2,"input_validation_type",3,"format_type",2,"attribute_unit_list",List.of("cm","m")));
        assertThat(fixed(List.of(length),List.of(),Map.of("fixedAttributes",Map.of("garmentLength","59.5 cm"))))
                .isEqualTo(List.of(Map.of("attribute_id",11,"attribute_value_list",List.of(Map.of("value_id",0,"original_value_name","59.5","value_unit","cm")))));
        assertThatThrownBy(() -> fixed(List.of(length),List.of(),Map.of("fixedAttributes",Map.of("garmentLength","59.5"))))
                .hasMessageContaining("衣长");
    }
}
