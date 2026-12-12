package org.deveco.code.acp

import org.deveco.code.search.SearchArtifactKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GlobalSearchParsingTest {
    @Test
    fun parsesSearchResponseAndToleratesMissingOptionalFields() {
        val api = DevEcoHttpApi("http://localhost", null, null)
        val result = api.parseGlobalSearch(
            """
            {
              "sessions": [{
                "sessionID": "ses_1",
                "title": "Fix parser",
                "scope": {
                  "projectID": "proj_1",
                  "workspaceID": "ws_1",
                  "directory": "/tmp/project",
                  "displayName": "Project / Main"
                },
                "snippet": "parser failure",
                "updatedAt": 1710000000000,
                "archived": true,
                "matchCount": 2
              }],
              "groups": [{
                "scope": {
                  "projectID": "proj_1",
                  "directory": "/tmp/project",
                  "displayName": "Project"
                },
                "name": "Project",
                "sessionCount": 3,
                "updatedAt": 1710000000000
              }],
              "artifacts": [{
                "scope": {
                  "projectID": "proj_1",
                  "directory": "/tmp/project",
                  "displayName": "Project"
                },
                "sessionID": "ses_1",
                "path": "/tmp/project/docs/guide.md",
                "relativePath": "docs/guide.md",
                "name": "guide.md",
                "kind": "markdown",
                "updatedAt": 1710000000000,
                "status": "added"
              }],
              "totals": {"all": 3, "sessions": 1, "groups": 1, "artifacts": 1}
            }
            """.trimIndent(),
        )

        assertEquals("ses_1", result.sessions.single().sessionID)
        assertEquals("ws_1", result.sessions.single().scope.workspaceID)
        assertEquals(true, result.sessions.single().archived)
        assertNull(result.groups.single().scope.workspaceID)
        assertEquals(SearchArtifactKind.MARKDOWN, result.artifacts.single().kind)
        assertNull(result.artifacts.single().sizeBytes)
        assertEquals(3, result.totals.all)
    }

    @Test
    fun returnsEmptyResultForMalformedPayload() {
        val api = DevEcoHttpApi("http://localhost", null, null)
        assertEquals(0, api.parseGlobalSearch("{").totals.all)
        assertEquals(0, api.parseGlobalSearch("""{"sessions":{},"groups":null,"artifacts":0}""").totals.all)
    }
}
