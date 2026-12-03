package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ProductPrintFaceArtworkTest {
    private final ObjectMapper json = new ObjectMapper();

    private static ProductPrintImagePlan.Slot slot(String style) {
        return new ProductPrintImagePlan.Slot(style, List.of(), "生成红色", ProductPrintImagePlan.PAIRED_COLOR,
                style + "-back", style + "-front");
    }

    private static ProductPrintProductionService.PrintSideLayout sides(String style, String front, String back) {
        return new ProductPrintProductionService.PrintSideLayout(style, front, back, style + "-front",
                style + "-back", "front-base", "back-base", "pair");
    }

    private static void assertFace(ProductPrintImagePlan.Slot face, String layout, String master) {
        assertEquals(layout, face.sourceKey());
        assertEquals(master, face.referenceKey());
        assertEquals(master == null ? ProductPrintImagePlan.FLATLAY_FACE : ProductPrintImagePlan.FLATLAY_ART, face.size());
    }

    @Test void eachStyleAndFaceKeepsItsOwnOriginalWhenFreezingAndRestoringThePlan() {
        var old = new ProductPrintImagePlan("模板", List.of(slot("shared"), slot("different"), slot("backOnly")));
        var requested = new ArrayList<String>();
        var plan = old.withArtwork(List.of(sides("different", "front-logo", "back-text"),
                sides("backOnly", null, "rear-only"), sides("shared", "logo", "logo")), id -> {
            requested.add(id);
            return "archive/" + id;
        });
        assertEquals(4, requested.size());
        Map<String, Object> saved = json.readValue(json.writeValueAsBytes(Map.of(ProductPrintImagePlan.SNAPSHOT, plan)),
                new TypeReference<>() {});
        var work = ProductPrintImagePlan.read(saved, json).work();
        assertEquals(3, work.pairs().size());
        var first = work.pairs().get(0);
        assertFace(work.slots().get(first.front()), "shared-front", "archive/logo");
        assertFace(work.slots().get(first.back()), "shared-back", "archive/logo");
        var second = work.pairs().get(1);
        assertFace(work.slots().get(second.front()), "different-front", "archive/front-logo");
        assertFace(work.slots().get(second.back()), "different-back", "archive/back-text");
        var third = work.pairs().get(2);
        assertFace(work.slots().get(third.front()), "backOnly-front", null);
        assertFace(work.slots().get(third.back()), "backOnly-back", "archive/rear-only");
    }

    @Test void replacingOnlyTheBackMasterChangesOnlyThatFaceAndTheOutputJob() {
        var base = new ProductPrintImagePlan("款", List.of(slot("style")));
        var sides = List.of(sides("style", "front", "back"));
        var first = base.withArtwork(sides, id -> "old/" + id).work();
        var next = base.withArtwork(sides, id -> id.equals("back") ? "new/back" : "old/front").work();
        var repeated = base.withArtwork(sides, id -> "old/" + id).work();
        for (int i = 0; i < first.slots().size(); i++) {
            var id = first.slots().get(i).jobId("tenant", "capture", i, json);
            assertEquals(id, repeated.slots().get(i).jobId("tenant", "capture", i, json));
            var changed = next.slots().get(i).jobId("tenant", "capture", i, json);
            assertEquals(i == first.pairs().getFirst().front(), id.equals(changed));
        }
    }

    @Test void unresolvedOrConflictingMastersCannotBeSubmittedAndOldSnapshotsStillUseOneReference() {
        var plan = new ProductPrintImagePlan("款", List.of(slot("style")));
        assertThrows(BusinessException.class, () -> plan.withArtwork(List.of(sides("style", null, "lost")), id -> null));
        assertThrows(BusinessException.class, () -> plan.withArtwork(List.of(sides("style", null, "logo"),
                sides("style", null, "other")), id -> id));
        assertThrows(BusinessException.class, () -> plan.withArtwork(List.of(sides("other", null, "logo")), id -> id));
        var old = Map.of("name", "款", "slots", List.of(Map.of("label", "style", "variants", List.of(),
                "prompt", "生成红色", "size", ProductPrintImagePlan.PAIRED_COLOR, "referenceKey", "style-back", "sourceKey", "style-front")));
        var work = ProductPrintImagePlan.read(Map.of(ProductPrintImagePlan.SNAPSHOT, old), json).work();
        var pair = work.pairs().getFirst();
        assertFace(work.slots().get(pair.front()), "style-front", null);
        assertFace(work.slots().get(pair.back()), "style-back", null);
        assertEquals(plan.work().slots(), work.slots());
    }
}
