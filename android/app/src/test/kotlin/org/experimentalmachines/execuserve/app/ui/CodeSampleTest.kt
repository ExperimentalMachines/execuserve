package org.experimentalmachines.execuserve.app.ui

import org.experimentalmachines.execuserve.host.ExampleRequest
import org.junit.Assert.assertEquals
import org.junit.Test

class CodeSampleTest {
    private fun parts(code: String) = codeParts(code).groupBy({ it.second }, { code.substring(it.first) })

    @Test fun aRequestIsColouredByWhatEachPieceIs() {
        val parts = parts(ExampleRequest.curl(ExampleRequest.Api.OPENAI, "http://127.0.0.1:18080/v1", "es-adb…1953", "gemma-3-1b-it"))
        assertEquals(listOf("curl", "-H", "-H", "-d"), parts[CodePart.COMMAND])
        assertEquals(listOf("\"model\"", "\"max_tokens\"", "\"messages\"", "\"role\"", "\"content\""), parts[CodePart.KEY])
        // The address is in none of them: it keeps the text's own colour.
        assertEquals(
            listOf("\"Authorization: Bearer es-adb…1953\"", "\"Content-Type: application/json\"", "\"gemma-3-1b-it\"", "\"user\"", "\"Hello!\""),
            parts[CodePart.TEXT],
        )
        assertEquals(listOf("200"), parts[CodePart.NUMBER])
    }

    @Test fun xmlIsColouredByTagAttributeAndValue() {
        val parts = parts("<?xml version=\"1.0\"?>\n<domain includeSubdomains=\"false\">127.0.0.1</domain>")
        assertEquals(listOf("<?xml", "?>", "<domain", ">", "</domain", ">"), parts[CodePart.COMMAND])
        assertEquals(listOf("version", "includeSubdomains"), parts[CodePart.KEY])
        assertEquals(listOf("\"1.0\"", "\"false\""), parts[CodePart.TEXT])
    }
}
