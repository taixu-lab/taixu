package top.wkbin.taixu.core.markdown

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import top.wkbin.taixu.core.model.ChunkedText

class TexMathDelimitersTest {

    @After
    fun clear() = clearParsedMarkdownCaches()

    @Test
    fun `normalizes inline and standalone block tex delimiters without shifting offsets`() {
        val source = "设\\(a_1 + b_2 = c\\)且数组arr\\[0\\]保持不变。\n\n\\[\n\\frac{1}{2}\n\\]\n\n```tex\n\\(literal\\)\n```"
        val normalized = TexMathDelimiters.normalize(source)
        assertEquals(source.length, normalized.length)
        assertTrue(normalized.contains("设\$\$a_1 + b_2 = c\$\$且数组arr\\[0\\]保持不变。"))
        assertTrue(normalized.contains("\$\$\n\\frac{1}{2}\n\$\$"))
        assertTrue(normalized.contains("```tex\n\\(literal\\)\n```"))
    }

    @Test
    fun `leaves unclosed delimiters and inline code backticks untouched`() {
        val source = "行内代码 `\\(x\\)` 与未闭合 \\(x + 1"
        assertEquals(source, TexMathDelimiters.normalize(source))
    }

    @Test
    fun `parses single-line and multi-line math blocks`() {
        val md = "前文\n\n\$\$E = mc^2\$\$\n\n\\[\n\\int_0^1 x\\,dx = \\frac{1}{2}\n\\]\n\n后文"
        val blocks = parseMarkdownBlocks(md, cache = false)
        assertEquals(MdParagraph("前文"), blocks[0])
        assertEquals(MdMathBlock("E = mc^2", "\$\$E = mc^2\$\$"), blocks[1])
        assertEquals(MdMathBlock("\\int_0^1 x\\,dx = \\frac{1}{2}", "\$\$\n\\int_0^1 x\\,dx = \\frac{1}{2}\n\$\$"), blocks[2])
        assertEquals(MdParagraph("后文"), blocks[3])
    }

    @Test
    fun `finds inline math next to CJK characters while rejecting currency expressions`() {
        val text = "设\$x^2+y^2=1\$成立，价格\$4 和 \$z\$ 与 \$100-\$200 以及 `\$code\$`"
        val tokens = TexMathDelimiters.findInlineMath(text)
        assertEquals(listOf("x^2+y^2=1", "z"), tokens.map { it.latex })
    }

    @Test
    fun `incremental markdown keeps blank lines inside math blocks uncommitted until closed`() {
        val source = "intro\n\n$$\na = 1\n\nb = 2\n$$\n\noutro"
        val builder = ChunkedText.Builder()
        val parser = IncrementalMarkdown { parseMarkdownBlocks(it, cache = false) }
        source.chunked(3).forEach { delta ->
            builder.append(delta)
            parser.update(builder.snapshot())
        }
        assertEquals(parseMarkdownBlocks(source, cache = false), parser.update(builder.snapshot()))
    }
}
