package org.deveco.code.attention

import org.junit.Assert.assertEquals
import org.junit.Test

class PermissionToastDetailTest {

    @Test
    fun `keeps the rule title and the concrete target`() {
        assertEquals(
            "该操作需要访问外部目录，请授权使用\n/Users/example/project",
            permissionToastDetail("该操作需要访问外部目录，请授权使用", "/Users/example/project"),
        )
    }

    @Test
    fun `falls back to the rule title without a target`() {
        assertEquals(
            "该操作需要访问外部目录，请授权使用",
            permissionToastDetail("该操作需要访问外部目录，请授权使用", "  "),
        )
    }
}
