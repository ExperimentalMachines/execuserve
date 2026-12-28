package org.experimentalmachines.execuserve.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp

/** What a piece of code is, for its colour. */
internal enum class CodePart { COMMAND, KEY, TEXT, NUMBER }

// One group per CodePart, in its order; the first that matches at a place wins.
private val CODE_PARTS = Regex(
    """(^curl|(?<=\s)-\w(?=\s)|</?\??[\w-]+|[/?]?>)""" + // curl, its flags, an XML tag
        """|("\w+"(?=:)|\w+(?=="))""" + // a JSON key, an XML attribute
        """|("[^"]*")""" +
        """|((?<=: )\d+)""",
)

/**
 * The coloured pieces of [code]: a curl command with a JSON body, or XML, the two this app
 * shows. The highlighter that colours a chat's code reads an address's `//` as a comment and
 * greys the rest of the line, and does not know XML.
 */
internal fun codeParts(code: String): List<Pair<IntRange, CodePart>> = CODE_PARTS.findAll(code).map { match ->
    match.range to CodePart.entries.first { match.groups[it.ordinal + 1] != null }
}.toList()

/** Code as written: a line is never wrapped mid-word, it slides sideways instead. */
@Composable
internal fun CodeSample(code: String) {
    val tones = LocalTones.current
    val coloured = remember(code, tones) {
        buildAnnotatedString {
            append(code)
            codeParts(code).forEach { (range, part) ->
                val tone = when (part) {
                    CodePart.COMMAND -> tones.working
                    CodePart.KEY -> tones.failed
                    CodePart.TEXT -> tones.good
                    CodePart.NUMBER -> tones.attention
                }
                addStyle(SpanStyle(color = tone.color), range.first, range.last + 1)
            }
        }
    }
    Text(
        coloured,
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            // The page's own colour, not a panel grey: in dark the four colours read best on it (contrast.py).
            .background(MaterialTheme.colorScheme.background)
            .horizontalScroll(rememberScrollState())
            .padding(12.dp),
        style = Mono,
        softWrap = false,
    )
}
