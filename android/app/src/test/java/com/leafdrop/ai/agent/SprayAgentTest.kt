package com.leafdrop.ai.agent

import com.leafdrop.ai.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SprayAgentTest {
    @Test fun reportFromPixelsWithoutWorkspaceOrHistory() = runBlocking {
        val img = RgbImage(180,180,IntArray(32400) {
            val x=it%180-90
            val y=it/180-90
            if (x*x+y*y<=81) 0xf0f0f0 else 0x32781e
        })
        val r=SprayDetector(img).scan()
        val report=r.describe(r.summary(emptySet()),r.sensitivity(),0.0,false,null)
        assertTrue(report.contains("候选 1 处"))
        assertTrue(report.contains("阈值 31"))
        assertFalse(report.contains("处/mm²"))
        val ws=object : AgentWorkspacePort by FakeWorkspacePort() {
            override suspend fun sprayReport()=report
            override suspend fun getOverview(): OverviewSnapshot = error("unexpected workspace access")
        }
        val transport=RecordingTransport("""{"choices":[{"message":{"content":"prior"}}]}""",
            """{"choices":[{"message":{"content":"完成"}}]}""")
        val agent=AgentOrchestrator(ws,LlmClient(transport))
        val config=AgentConfig(apiKey="test-only")
        agent.sendMessage(config,"other-data")
        val answer=agent.sendMessage(config,SPRAY_REQUEST) as AgentTurnResult.Completed
        assertNull(answer.message.error)
        val body=transport.requests.last().bodyJson
        assertTrue(body.contains("候选 1 处"))
        assertFalse(body.contains("other-data"))
        assertFalse(body.contains("request_append_measurement"))
    }
}
