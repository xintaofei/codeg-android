package app.codeg.android.core.model

/*
 * Well-known model vendors, so adding one only takes its key — a copy of the desktop's
 * `src/lib/provider-presets.ts` (codeg 0.50.1). There is no preset route: the server stores a
 * provider's `presetId` as an opaque string, and the desktop finds the preset back by id to show
 * its label, so the ids here must be the desktop's exactly.
 *
 * Each preset lists the base URL of every wire format the vendor serves, in the shape
 * `ProviderEndpoint.baseUrl` takes (Anthropic: the root `/v1/messages` is joined to; OpenAI: up
 * to and including the version; Gemini: the host). A vendor with separate China and global
 * platforms has a preset for each.
 */

/** Which of a vendor's platforms a preset is for, when it has two. */
enum class ProviderPresetRegion { CN, GLOBAL }

data class ProviderPreset(
    val id: String,
    /** The vendor's own name; not translated. */
    val name: String,
    val region: ProviderPresetRegion? = null,
    val endpoints: List<ProviderEndpoint>,
    /** Where the vendor hands out API keys. */
    val keysUrl: String,
)

object ProviderPresets {
    private fun ep(protocol: ProviderProtocol, url: String) = ProviderEndpoint(protocol, url)
    private val anthropic = ProviderProtocol.AnthropicMessages
    private val chat = ProviderProtocol.OpenAiChat
    private val responses = ProviderProtocol.OpenAiResponses
    private val gemini = ProviderProtocol.Gemini

    val ALL: List<ProviderPreset> = listOf(
        ProviderPreset(
            "anthropic", "Anthropic", null,
            listOf(ep(anthropic, "https://api.anthropic.com")),
            "https://console.anthropic.com/settings/keys",
        ),
        ProviderPreset(
            "openai", "OpenAI", null,
            listOf(ep(responses, "https://api.openai.com/v1"), ep(chat, "https://api.openai.com/v1")),
            "https://platform.openai.com/api-keys",
        ),
        ProviderPreset(
            "gemini", "Google Gemini", null,
            listOf(
                ep(gemini, "https://generativelanguage.googleapis.com"),
                ep(chat, "https://generativelanguage.googleapis.com/v1beta/openai"),
            ),
            "https://aistudio.google.com/apikey",
        ),
        ProviderPreset(
            "deepseek", "DeepSeek", null,
            listOf(ep(anthropic, "https://api.deepseek.com/anthropic"), ep(chat, "https://api.deepseek.com/v1")),
            "https://platform.deepseek.com/api_keys",
        ),
        ProviderPreset(
            "moonshot-cn", "Kimi", ProviderPresetRegion.CN,
            listOf(ep(anthropic, "https://api.moonshot.cn/anthropic"), ep(chat, "https://api.moonshot.cn/v1")),
            "https://platform.moonshot.cn/console/api-keys",
        ),
        ProviderPreset(
            "moonshot", "Kimi", ProviderPresetRegion.GLOBAL,
            listOf(ep(anthropic, "https://api.moonshot.ai/anthropic"), ep(chat, "https://api.moonshot.ai/v1")),
            "https://platform.moonshot.ai/console/api-keys",
        ),
        ProviderPreset(
            "zhipu", "Zhipu GLM", ProviderPresetRegion.CN,
            listOf(ep(anthropic, "https://open.bigmodel.cn/api/anthropic"), ep(chat, "https://open.bigmodel.cn/api/paas/v4")),
            "https://open.bigmodel.cn/usercenter/proj-mgmt/apikeys",
        ),
        ProviderPreset(
            "zai", "Z.ai", ProviderPresetRegion.GLOBAL,
            listOf(ep(anthropic, "https://api.z.ai/api/anthropic"), ep(chat, "https://api.z.ai/api/paas/v4")),
            "https://z.ai/manage-apikey/apikey-list",
        ),
        ProviderPreset(
            "bailian", "Alibaba Bailian (Qwen)", ProviderPresetRegion.CN,
            listOf(
                ep(anthropic, "https://dashscope.aliyuncs.com/apps/anthropic"),
                ep(chat, "https://dashscope.aliyuncs.com/compatible-mode/v1"),
            ),
            "https://bailian.console.aliyun.com/?tab=model#/api-key",
        ),
        ProviderPreset(
            "qwen", "Alibaba Model Studio (Qwen)", ProviderPresetRegion.GLOBAL,
            listOf(
                ep(anthropic, "https://dashscope-intl.aliyuncs.com/apps/anthropic"),
                ep(chat, "https://dashscope-intl.aliyuncs.com/compatible-mode/v1"),
            ),
            "https://modelstudio.console.alibabacloud.com/?tab=playground#/api-key",
        ),
        ProviderPreset(
            "minimax-cn", "MiniMax", ProviderPresetRegion.CN,
            listOf(ep(anthropic, "https://api.minimaxi.com/anthropic"), ep(chat, "https://api.minimaxi.com/v1")),
            "https://platform.minimaxi.com/user-center/basic-information/interface-key",
        ),
        ProviderPreset(
            "minimax", "MiniMax", ProviderPresetRegion.GLOBAL,
            listOf(ep(anthropic, "https://api.minimax.io/anthropic"), ep(chat, "https://api.minimax.io/v1")),
            "https://platform.minimax.io/user-center/basic-information/interface-key",
        ),
        ProviderPreset(
            "openrouter", "OpenRouter", null,
            listOf(ep(anthropic, "https://openrouter.ai/api"), ep(chat, "https://openrouter.ai/api/v1")),
            "https://openrouter.ai/keys",
        ),
        ProviderPreset(
            "siliconflow-cn", "SiliconFlow", ProviderPresetRegion.CN,
            listOf(ep(chat, "https://api.siliconflow.cn/v1")),
            "https://cloud.siliconflow.cn/account/ak",
        ),
        ProviderPreset(
            "siliconflow", "SiliconFlow", ProviderPresetRegion.GLOBAL,
            listOf(ep(chat, "https://api.siliconflow.com/v1")),
            "https://cloud.siliconflow.com/account/ak",
        ),
    )

    /** The preset [id] names, or null (none, or one this build does not know). */
    fun find(id: String?): ProviderPreset? = id?.takeIf { it.isNotEmpty() }?.let { ALL.firstOrNull { p -> p.id == it } }
}
