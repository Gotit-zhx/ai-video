package com.yingdao.aicommerce.product.application.provider;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Objects;

final class ListingMaterialNames {
    private ListingMaterialNames() {}

    static String canonical(String material) {
        return compact(english(material));
    }

    static String english(String material) {
        String text = Objects.toString(material, "").strip();
        return switch (compact(text)) {
            case "混纺", "混紡", "混纺面料", "混紡面料", "混合纤维", "混合纖維",
                 "blend", "blends", "blended", "blendfabric", "blendedfabric", "blendedfabrics", "fabricblend",
                 "mixedfabric", "mixedfabrics", "mixedfiber", "mixedfibers", "mixedfibre", "mixedfibres",
                 "mixedmaterial", "mixedmaterials" -> "Blended Fabric";
            case "棉", "棉质", "棉質", "棉布", "kapas" -> "Cotton";
            case "棉混纺", "棉混紡", "棉质混纺", "棉質混紡" -> "Cotton Blend";
            case "聚酯纤维", "聚酯纖維", "涤纶", "滌綸", "poliester" -> "Polyester";
            case "尼龙", "尼龍", "锦纶", "錦綸", "nilon" -> "Nylon";
            case "亚麻", "亞麻" -> "Linen";
            case "真丝", "真絲" -> "Silk";
            case "氨纶", "氨綸", "elastane" -> "Spandex";
            default -> text;
        };
    }

    private static String compact(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\p{Z}\\p{Pd}_]+", "");
    }
}
