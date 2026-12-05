package com.wangzan101.mika.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本分支的 OpenAI 兼容视频后端:任何 http(s) 网关;模型框可填多个 ID,第一个是基础模型(5/8/10 秒),其余按 ID 里的秒数对应长视频。 */
class OpenAiVideosTest {
    @Test fun servesAnyHttpAddressButArkStaysOnSeedance() {
        assertTrue(OpenAiVideos.serves("https://relay.example.com/v1"))
        assertTrue(OpenAiVideos.serves("http://192.168.1.2:8080/v1"))
        assertFalse(OpenAiVideos.serves("not a url"))
        assertSame(ArkSeedance, VideoBackends.forBaseUrl("https://ark.cn-beijing.volces.com/api/v3"))
        assertSame(OpenAiVideos, VideoBackends.of("openai-videos"))
    }

    @Test fun durationChoicesComeFromTheListedModels() {
        assertEquals(listOf(5, 8, 10), OpenAiVideos.capabilities("base-model").durationChoices)
        assertEquals(listOf(5, 8, 10, 20, 30), OpenAiVideos.capabilities("base, long-20s, long-30s").durationChoices)
    }

    @Test fun theModelIsPickedByDuration() {
        val ids = "base, long-20s, long-30s"
        assertEquals("base", OpenAiVideos.modelFor(ids, 8))
        assertEquals("long-20s", OpenAiVideos.modelFor(ids, 20))
        assertEquals("long-30s", OpenAiVideos.modelFor(ids, 30))
        assertEquals("base", OpenAiVideos.modelFor(ids, 40))
    }
}
