package top.wkbin.taixu.harness

import org.junit.Assert.assertEquals
import org.junit.Test
import top.wkbin.taixu.core.model.McpToolInfo

class McpToolMountResolverMonotonicTest {

    private fun tool(serverId: String, name: String) =
        McpToolInfo(serverId = serverId, serverName = "srv-$serverId", name = name, description = "")

    @Test
    fun `session mounted tools remain monotonic and append new tools at tail`() {
        val initial = listOf(tool("s1", "alpha"), tool("s1", "beta"))
        // 即使 beta 在后续轮次从可用候选中消失，前缀仍保留；新工具 gamma 追加在末尾
        val nextCandidates = listOf(tool("s1", "alpha"), tool("s2", "gamma"))

        val merged = mergeSessionMountedTools(initial, nextCandidates)
        assertEquals(
            listOf("s1/alpha", "s1/beta", "s2/gamma"),
            merged.map { "${it.serverId}/${it.name}" },
        )
    }

    @Test
    fun `empty candidate keeps previous mounted prefix intact`() {
        val initial = listOf(tool("s1", "alpha"))
        val merged = mergeSessionMountedTools(initial, emptyList())
        assertEquals(listOf("s1/alpha"), merged.map { "${it.serverId}/${it.name}" })
    }
}
