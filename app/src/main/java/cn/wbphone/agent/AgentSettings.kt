package cn.wbphone.agent

import android.content.Context
import android.content.SharedPreferences

/**
 * 用户配置。令牌不在这里——它在 Auth 的 Keystore 加密存储里。
 */
class AgentSettings(context: Context) {

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("wb_phone_agent", Context.MODE_PRIVATE)

    var model: String
        get() = sp.getString(KEY_MODEL, Config.MODEL) ?: Config.MODEL
        set(value) = sp.edit().putString(KEY_MODEL, value.trim()).apply()

    /**
     * 用户自定义的模型通道（JSON，见 [ProviderCodec]）。
     *
     * 存成整串而不是一条条拆开：通道数量少、改动低频，整串写入不会有「半条」的中间态。
     * 解析失败的退化由 [ProviderCodec.fromJson] 兜住（坏条目跳过），不会让设置页崩。
     */
    var providerList: String
        get() = sp.getString(KEY_PROVIDERS, "") ?: ""
        set(value) = sp.edit().putString(KEY_PROVIDERS, value).apply()

    /**
     * 思考深度（[Think.LOW] / [Think.STD] / [Think.HIGH]）。
     *
     * 默认标准 = 不往请求体里加参数，和旧版逐字节一致。选低就是真的少想：
     * 实测每 100 个思考 token 约 1.9 秒，这是回答快慢唯一有效的旋钮。
     */
    var thinkLevel: Int
        get() = Think.clamp(sp.getInt(KEY_THINK_LEVEL, Config.THINK_LEVEL))
        set(value) = sp.edit().putInt(KEY_THINK_LEVEL, Think.clamp(value)).apply()

    /**
     * 哪个模型明确拒绝过 `reasoning_effort`。
     *
     * 记下来是为了别每一轮都白打一次注定失败的请求（那是整整一次往返的延迟，
     * 而且要用户等着看报错）。换模型后自动重试——不同上游支持度不一样。
     * 空串 = 没有已知的拒绝。
     */
    var effortRejectedFor: String
        get() = sp.getString(KEY_EFFORT_REJECTED, "") ?: ""
        set(value) = sp.edit().putString(KEY_EFFORT_REJECTED, value.trim()).apply()

    /** 上次登录的账号昵称，只用于界面显示，不是凭证。 */
    var lastAccountName: String
        get() = sp.getString(KEY_ACCOUNT, "") ?: ""
        set(value) = sp.edit().putString(KEY_ACCOUNT, value).apply()

    /** 保留的对话轮数，0 表示不限制（内存里，别设太大）。 */
    var onboardingDone: Boolean
        get() = sp.getBoolean(KEY_ONBOARDING, false)
        set(value) = sp.edit().putBoolean(KEY_ONBOARDING, value).apply()

    /**
     * 任务结束后自动把对话页拉回前台。你在别的应用里交代的事，做完理应叫你回来看结果。
     * Android 10+ 对后台启动界面有限制，vivo 这类系统需要给「后台弹出界面」权限，
     * 没给时会退回一条通知，点一下也能回来。
     */
    var autoReturn: Boolean
        get() = sp.getBoolean(KEY_AUTO_RETURN, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_RETURN, value).apply()

    /**
     * 用户是否要这个能力。自动写回只看这个，不看系统里的开关——
     * 开关关了恰恰是要修的状态；用户主动关掉这个开关，我们才真的停手。
     */
    var a11yWanted: Boolean
        get() = sp.getBoolean(KEY_A11Y_WANTED, true)
        set(value) = sp.edit().putBoolean(KEY_A11Y_WANTED, value).apply()

    /**
     * 本地网关（给 dsh-Go 当 OpenAI 渠道用）是否随保活服务一起开着。
     * 默认开：只监听回环，留着不额外耗电，但 dsh-Go 随时能连上。
     */
    var gatewayOn: Boolean
        get() = sp.getBoolean(KEY_GATEWAY_ON, true)
        set(value) = sp.edit().putBoolean(KEY_GATEWAY_ON, value).apply()

    /**
     * 长期记忆：把工作台 memory.md 里记下的偏好/事实注入每次请求。
     * 默认开。关掉后记忆文件还在，只是不再往系统提示里放。
     */
    var memoryOn: Boolean
        get() = sp.getBoolean(KEY_MEMORY_ON, true)
        set(value) = sp.edit().putBoolean(KEY_MEMORY_ON, value).apply()

    /**
     * 技能包：把工作台 skills/ 里的技能清单注入系统提示，让模型按需 skill_load。
     * 默认开。关掉后索引不再注入，模型也就不知道该加载什么。
     */
    var skillsOn: Boolean
        get() = sp.getBoolean(KEY_SKILLS_ON, true)
        set(value) = sp.edit().putBoolean(KEY_SKILLS_ON, value).apply()

    /**
     * 每早简报：把今天到期的待办、你关注的话题在热榜上的命中攒成一条通知。
     *
     * 默认关：早上第一条通知应该是真事，而不是我们猜他想看的。开了之后
     * 「定时任务」列表里会出现一张「每早简报」的卡，时间是 08:00，能改、能删。
     */
    var briefOn: Boolean
        get() = sp.getBoolean(KEY_BRIEF_ON, false)
        set(value) = sp.edit().putBoolean(KEY_BRIEF_ON, value).apply()

    /**
     * 被单独停用的技能名。
     *
     * 为什么是「禁用名单」而不是「启用名单」：技能是可以随时往 skills/ 里加的，
     * 用启用名单的话，新加的文件默认是关的，用户得先去设置里勾一下才能用。
     */
    var disabledSkills: Set<String>
        get() = (sp.getString(KEY_SKILLS_OFF, "") ?: "")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        set(value) = sp.edit().putString(KEY_SKILLS_OFF, value.joinToString(",")).apply()

    /**
     * 悬浮状态窗：任务切到别的应用上时，小胶囊浮着显示它在干什么。
     * 默认开。系统「显示在应用上层」没授权时它自己空转，不会烦人。
     */
    var floatOn: Boolean
        get() = sp.getBoolean(KEY_FLOAT_ON, true)
        set(value) = sp.edit().putBoolean(KEY_FLOAT_ON, value).apply()

    /**
     * 语音朗读：每轮回答说完自动念出来。
     * **默认关**——办公室、地铁里自动出声是打扰；想听再点轮末的「朗读」。
     * 开了之后长回答会被截断（先说重点，细节留着自己看）。
     */
    var voiceOn: Boolean
        get() = sp.getBoolean(KEY_VOICE_ON, false)
        set(value) = sp.edit().putBoolean(KEY_VOICE_ON, value).apply()

    /**
     * 人情味：回答带情绪、先共情再干活（豆包那种语气）。
     * **默认关**——干活型回答要的是干脆利落，语气段也不该常驻烧 token；
     * 想聊天的用户自己开，开了也随时能关回去。
     */
    var emotionOn: Boolean
        get() = sp.getBoolean(KEY_EMOTION_ON, false)
        set(value) = sp.edit().putBoolean(KEY_EMOTION_ON, value).apply()

    /**
     * 上次实测能通过上游渠道校验的请求体档位。
     * 存下来是为了冷启动时直接从这档开始——否则每次开应用都要先吃一发 11128 才知道该用哪档。
     */
    var gatewayLevel: Int
        get() = sp.getInt(KEY_GATEWAY_LEVEL, 0)
        set(value) = sp.edit().putInt(KEY_GATEWAY_LEVEL, value).apply()

    /**
     * 是否允许模型执行 shell 命令。
     *
     * **默认关**。这是唯一一个「模型能做的事超出沙箱」的开关——文件工具被锁在工作台目录里，
     * 而 shell 能跑任何 app 权限范围内的命令。默认关不是不信任模型，是不给一个还没被
     * 真实使用检验过的能力开放默认入口。
     */
    var shellOn: Boolean
        get() = sp.getBoolean(KEY_SHELL_ON, false)
        set(value) = sp.edit().putBoolean(KEY_SHELL_ON, value).apply()

    /**
     * Python 环境（proot + Alpine rootfs）。
     *
     * **默认关**。开启后模型可以跑 .py 脚本，但首次使用会后台下载约 16MB 的运行环境，
     * 这个流量和存储开销得让用户自己点头；不用 Python 的用户一分钱都不用花。
     */
    var pyOn: Boolean
        get() = sp.getBoolean(KEY_PY_ON, false)
        set(value) = sp.edit().putBoolean(KEY_PY_ON, value).apply()

    /**
     * MCP 外部工具服务。**默认关**——配置文件（工作台 mcp.json）模型随时能写，
     * 但开关只有用户能拨：没有这道闸，模型写一份配置就能接上任意服务器，
     * 等于绕过了整个审批体系。开着时每次对话前会连接配置里的服务并注册工具。
     */
    var mcpOn: Boolean
        get() = sp.getBoolean(KEY_MCP_ON, false)
        set(value) = sp.edit().putBoolean(KEY_MCP_ON, value).apply()

    /**
     * 被用户明确启用的 MCP 服务名（mcp.json 里的 name）。
     *
     * 为什么是「启用名单」而不是技能包那种「禁用名单」：技能是用户自己放进 skills/ 的，
     * 新文件默认开没风险；mcp.json 在工作台里**模型随时能写**——用禁用名单的话，
     * 模型往配置里加一个新服务就自动连上了，等于绕过了闸门。所以这里必须反过来：
     * 新出现的服务一律默认关，只有用户在设置页拨了才连。
     */
    /**
     * 拓展页卡片顺序（id 逗号分隔）。空串 = 按注册表默认序；管理页排序后落这里。
     * 存全量 id 列表而不是「第 n 个换到第 m 个」——注册表加减卡不用迁移。
     */
    var cardOrder: List<String>
        get() = (sp.getString(KEY_CARD_ORDER, "") ?: "")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        set(value) = sp.edit().putString(KEY_CARD_ORDER, value.joinToString(",")).apply()

    /** 被用户关掉的卡片 id。关掉 = 拓展页不显示（不是灰卡），数据与缓存都保留。 */
    var cardOff: Set<String>
        get() = (sp.getString(KEY_CARD_OFF, "") ?: "")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        set(value) = sp.edit().putString(KEY_CARD_OFF, value.joinToString(",")).apply()

    var mcpAllowed: Set<String>
        get() = (sp.getString(KEY_MCP_ALLOWED, "") ?: "")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        set(value) = sp.edit().putString(KEY_MCP_ALLOWED, value.joinToString(",")).apply()

    /**
     * 不打扰模式（后台虚拟屏）。默认关——它需要 Shizuku + 建屏两道前置，
     * 且后台任务只能跑只读档，不是人人都用得上的能力。
     * 开关只管「愿不愿意用」；屏和 Shizuku 的实际状态在启用时自检，缺什么报什么。
     */
    var quietDisplayOn: Boolean
        get() = sp.getBoolean(KEY_QUIET_DISPLAY_ON, false)
        set(value) = sp.edit().putBoolean(KEY_QUIET_DISPLAY_ON, value).apply()

    companion object {
        private const val KEY_MODEL = "model"
        private const val KEY_PROVIDERS = "providers"
        private const val KEY_THINK_LEVEL = "think_level"
        private const val KEY_EFFORT_REJECTED = "effort_rejected_for"
        private const val KEY_ACCOUNT = "last_account"
        private const val KEY_ONBOARDING = "onboarding_done"
        private const val KEY_AUTO_RETURN = "auto_return"
        private const val KEY_A11Y_WANTED = "a11y_wanted"
        private const val KEY_GATEWAY_ON = "gateway_on"
        private const val KEY_MEMORY_ON = "memory_on"
        private const val KEY_BRIEF_ON = "brief_on"
        private const val KEY_GATEWAY_LEVEL = "gateway_level"
        private const val KEY_FLOAT_ON = "float_on"
        private const val KEY_SHELL_ON = "shell_on"
        private const val KEY_PY_ON = "py_on"
        private const val KEY_MCP_ON = "mcp_on"
        private const val KEY_MCP_ALLOWED = "mcp_allowed"
        private const val KEY_CARD_ORDER = "card_order"
        private const val KEY_CARD_OFF = "card_off"
        private const val KEY_QUIET_DISPLAY_ON = "quiet_display_on"
        private const val KEY_SKILLS_ON = "skills_on"
        private const val KEY_SKILLS_OFF = "skills_off"
        private const val KEY_VOICE_ON = "voice_on"
        private const val KEY_EMOTION_ON = "emotion_on"
    }
}
