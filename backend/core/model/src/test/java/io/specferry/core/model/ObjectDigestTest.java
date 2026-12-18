package io.specferry.core.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ObjectDigestTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static IrObject sampleOperation() {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("protocol", "http");
        payload.putObject("manual").put("summary", "查询订单");
        payload.putObject("runtime").put("elapsedMs", 12);
        return IrObject.of(ObjectKind.OPERATION, ObjectId.of("114c65a9-e826-4240-be44-10a729b04e17"),
                ObjectId.of("95899cd0-0335-4550-8827-02c77453b220"), "a100", payload);
    }

    @Test
    void digestIgnoresVolatileFieldsAndPayloadKeyOrder() {
        IrObject withRuntime = sampleOperation();

        ObjectNode reorderedPayload = MAPPER.createObjectNode();
        reorderedPayload.putObject("manual").put("summary", "查询订单");
        reorderedPayload.put("protocol", "http");
        reorderedPayload.putObject("runtime").put("elapsedMs", 999);
        IrObject reordered = IrObject.of(ObjectKind.OPERATION, withRuntime.id(), withRuntime.parentId(),
                withRuntime.orderKey(), reorderedPayload);

        assertThat(ObjectDigest.full(reordered)).isEqualTo(ObjectDigest.full(withRuntime));
    }

    @Test
    void digestChangesWhenMeaningfulFieldChanges() {
        IrObject original = sampleOperation();
        IrObject renamed = IrObject.of(ObjectKind.OPERATION, original.id(), original.parentId(),
                "a200", original.payload());

        assertThat(ObjectDigest.full(renamed)).isNotEqualTo(ObjectDigest.full(original));
    }

    @Test
    void rootHashIsOrderIndependentAndEmptyStable() {
        ObjectId a = ObjectId.of("114c65a9-e826-4240-be44-10a729b04e17");
        ObjectId b = ObjectId.of("b5373b17-39c8-4314-a41e-04775011d04c");
        Sha256Digest da = Sha256Digest.of("a".getBytes());
        Sha256Digest db = Sha256Digest.of("b".getBytes());

        Map<ObjectId, Sha256Digest> one = new HashMap<>();
        one.put(a, da);
        one.put(b, db);
        Map<ObjectId, Sha256Digest> two = new HashMap<>();
        two.put(b, db);
        two.put(a, da);

        assertThat(ObjectDigest.root(one)).isEqualTo(ObjectDigest.root(two));
        // 固定规范 JSON 向量，防止根摘要实现调整时改变协议字节。
        assertThat(ObjectDigest.root(one).toHex()).isEqualTo(
                "80e1d75c5c68b2bff19aae58aaa8a8032e07253304709e5b71f70a73e2a1fd42");
        assertThat(ObjectDigest.emptyRoot()).isEqualTo(Sha256Digest.of("[]".getBytes()));
    }

    @Test
    void rootHashTracksMembershipAndContent() {
        ObjectId a = ObjectId.of("114c65a9-e826-4240-be44-10a729b04e17");
        ObjectId b = ObjectId.of("b5373b17-39c8-4314-a41e-04775011d04c");

        Map<ObjectId, Sha256Digest> only = Map.of(a, Sha256Digest.of("a".getBytes()));
        Map<ObjectId, Sha256Digest> both = Map.of(a, Sha256Digest.of("a".getBytes()),
                b, Sha256Digest.of("b".getBytes()));
        Map<ObjectId, Sha256Digest> changed = Map.of(a, Sha256Digest.of("c".getBytes()));

        assertThat(ObjectDigest.root(both)).isNotEqualTo(ObjectDigest.root(only));
        assertThat(ObjectDigest.root(changed)).isNotEqualTo(ObjectDigest.root(only));
    }

    @Test
    void tombstoneIsAFixedValue() {
        assertThat(ObjectDigest.tombstone()).isEqualTo(ObjectDigest.tombstone());
        assertThat(ObjectDigest.tombstone())
                .isEqualTo(Sha256Digest.of("{\"deleted\":true}".getBytes()));
    }
}
