package org.deveco.code.session

import com.agentclientprotocol.protocol.AcpExpectedError
import com.agentclientprotocol.protocol.JsonRpcException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelDeletedErrorTest {
    @Test
    fun `matches AcpExpectedError from the real mid-turn provider deletion`() {
        // Shape observed in the field: the SDK converts the backend's -32602
        // into AcpExpectedError, which only carries the message text.
        val err = AcpExpectedError("Invalid params: model not found: alibaba-cn/glm-5.2")
        assertEquals("alibaba-cn/glm-5.2", ModelDeletedError.name(err))
    }

    @Test
    fun `matches AcpExpectedError with a suggestions sentence and capital M`() {
        val err = AcpExpectedError("Model not found: alibaba-cn/glm-5.2. Did you mean: glm-5.2?")
        assertEquals("alibaba-cn/glm-5.2", ModelDeletedError.name(err))
    }

    @Test
    fun `matches JsonRpcException structurally via code and data`() {
        val err = JsonRpcException(
            -32602,
            "model not found: test/deleted-model",
            buildJsonObject {
                put("providerId", "test")
                put("modelId", JsonPrimitive("deleted-model"))
            },
        )
        assertEquals("test/deleted-model", ModelDeletedError.name(err))
    }

    @Test
    fun `falls back to unnamed when the error carries no usable IDs`() {
        val err = JsonRpcException(-32602, "model not found: ", buildJsonObject { })
        assertEquals("", ModelDeletedError.name(err))
    }

    @Test
    fun `unrelated invalidParams failures keep the fatal presentation`() {
        assertNull(ModelDeletedError.name(AcpExpectedError("Invalid params: expected object")))
        assertNull(ModelDeletedError.name(RuntimeException("model not found: a/b")))
    }

    @Test
    fun `wrong JSON-RPC code or null input does not match`() {
        assertNull(ModelDeletedError.name(JsonRpcException(-32603, "model not found: a/b", null)))
        assertNull(ModelDeletedError.name(null))
    }
}
