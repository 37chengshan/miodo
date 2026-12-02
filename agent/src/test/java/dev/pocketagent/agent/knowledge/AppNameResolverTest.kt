package dev.pocketagent.agent.knowledge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1c: the name a person said becomes the package to open, or a reason it cannot be.
 *
 * The bug this replaces: the planner wrote `pkg` itself, so a task about an app the model had never heard of
 * produced a guessed package id and the run failed at launch with "not installed" — an error blaming the phone
 * for the planner's mistake.
 */
class AppNameResolverTest {

    private val installed = listOf(
        AppNameResolver.InstalledApp("com.tencent.mm", "微信"),
        AppNameResolver.InstalledApp("com.xingin.xhs", "小红书"),
        AppNameResolver.InstalledApp("com.sankuai.meituan", "美团"),
        AppNameResolver.InstalledApp("com.sankuai.meituan.takeoutnew", "美团外卖"),
        AppNameResolver.InstalledApp("com.example.one", "测试应用甲"),
        AppNameResolver.InstalledApp("com.example.two", "测试应用乙"),
    )

    private fun pkg(said: String) = AppNameResolver.resolve(said, installed)

    @Test
    fun thePhonesOwnLabelWins() {
        assertEquals("com.tencent.mm", (pkg("微信") as AppNameResolver.Result.Resolved).pkg)
        assertEquals("com.xingin.xhs", (pkg("小红书") as AppNameResolver.Result.Resolved).pkg)
    }

    @Test
    fun spacingAndCaseDoNotMatter() {
        assertEquals("com.tencent.mm", (pkg("  微信 ") as AppNameResolver.Result.Resolved).pkg)
        assertEquals("com.xingin.xhs", (pkg("小红书") as AppNameResolver.Result.Resolved).pkg)
    }

    @Test
    fun theMostSpecificLabelWins() {
        // 美团外卖 is installed alongside 美团; saying the longer name must not open the shorter one.
        assertEquals("com.sankuai.meituan.takeoutnew", (pkg("美团外卖") as AppNameResolver.Result.Resolved).pkg)
        assertEquals("com.sankuai.meituan", (pkg("美团") as AppNameResolver.Result.Resolved).pkg)
    }

    @Test
    fun aLongerPhraseDoesNotResolveToAShorterLabel() {
        // "测试应用甲丁" is not 测试应用甲. The one-direction rule exists so a phrase naming something else is not
        // answered with the nearest app that happens to be a prefix of it.
        val result = pkg("测试应用甲丁丁丁")
        assertTrue("a longer phrase must not match a shorter label: $result", result !is AppNameResolver.Result.Resolved)
    }

    @Test
    fun twoInstalledAppsAnsweringToTheNameIsAmbiguousNotAGuess() {
        val twins = listOf(
            AppNameResolver.InstalledApp("com.a.one", "测试应用"),
            AppNameResolver.InstalledApp("com.a.two", "测试应用"),
        )
        val result = AppNameResolver.resolve("测试应用", twins)
        assertTrue("two identical labels must not be resolved by picking one", result is AppNameResolver.Result.Unresolved)
        val reason = (result as AppNameResolver.Result.Unresolved).reason
        assertEquals(
            listOf("com.a.one", "com.a.two"),
            (reason as AppNameResolver.Failure.Ambiguous).candidates,
        )
    }

    @Test
    fun aKnownAliasResolvesWhenTheAppIsInstalled() {
        // 饿了么 is in the alias table but not in the knowledge base (which only covers apps with guides).
        val phone = installed + AppNameResolver.InstalledApp("me.ele", "饿了么")
        assertEquals(
            "me.ele",
            (AppNameResolver.resolve("饿了么", phone) as AppNameResolver.Result.Resolved).pkg,
        )
        // And the English name for the same app.
        assertEquals(
            "me.ele",
            (AppNameResolver.resolve("Ele.me", phone) as AppNameResolver.Result.Resolved).pkg,
        )
    }

    @Test
    fun aKnownAppThatIsNotInstalledSaysSoRatherThanUnknown() {
        // A different message from an unknown name: the owner can see the name was understood, and the answer is
        // "install it", not "which app?".
        val result = AppNameResolver.resolve("钉钉", installed)
        assertTrue(result is AppNameResolver.Result.Unresolved)
        assertEquals(
            "com.alibaba.android.rimet",
            ((result as AppNameResolver.Result.Unresolved).reason as AppNameResolver.Failure.NotInstalled).pkg,
        )
    }

    @Test
    fun anUnknownNameIsUnknown() {
        assertEquals(
            AppNameResolver.Failure.NoSuchApp,
            (AppNameResolver.resolve("不存在的应用", installed) as AppNameResolver.Result.Unresolved).reason,
        )
        assertEquals(
            AppNameResolver.Failure.NoSuchApp,
            (AppNameResolver.resolve("   ", installed) as AppNameResolver.Result.Unresolved).reason,
        )
    }

    @Test
    fun theKnowledgeBaseAliasesAreUsedForAppsItCovers() {
        // The 36 apps with guides carry their own aliases; the resolver must not need a second table for them.
        val store = KnowledgeStore.load(
            object : ReferenceSource {
                override fun appIds() = listOf("wechat")
                override fun readAppMd(id: String) =
                    "---\nname: wechat\ndisplay: 微信\npackages: [\"com.tencent.mm\"]\naliases: [\"WeChat\", \"weixin\"]\n---\nbody"
                override fun referenceNames(id: String): List<String> = emptyList()
                override fun readReference(id: String, name: String) = null
            },
        )
        val phone = listOf(AppNameResolver.InstalledApp("com.tencent.mm", "WeChat"))
        // The label already answers it; this checks the alias path by asking for a name the label does not carry.
        assertEquals(
            "com.tencent.mm",
            (AppNameResolver.resolve("weixin", phone, store) as AppNameResolver.Result.Resolved).pkg,
        )
    }

    @Test
    fun everyKnownNameIsUniqueAcrossApps() {
        // A name in two tables with different packages would make the answer depend on lookup order.
        val byName = KnownApps.names().groupBy({ it.first.lowercase() }, { it.second })
        val clashes = byName.filterValues { it.toSet().size > 1 }
        assertTrue("a name points at more than one package: $clashes", clashes.isEmpty())
    }

    @Test
    fun englishLocaleEmulatorResolvesSettingsAndAllFourCoreAppsInOneStep() {
        val englishPhone = listOf(
            AppNameResolver.InstalledApp("com.android.settings", "Settings"),
            AppNameResolver.InstalledApp("com.tencent.mm", "WeChat"),
            AppNameResolver.InstalledApp("com.xunmeng.pinduoduo", "Pinduoduo"),
            AppNameResolver.InstalledApp("com.jingdong.app.mall", "JD"),
            AppNameResolver.InstalledApp("com.MobileTicket", "Railway 12306"),
        )
        assertEquals(
            "com.android.settings",
            (AppNameResolver.resolveFromSentence("打开设置，进入 Display & touch 页面，查看当前字体大小", englishPhone)
                as AppNameResolver.Result.Resolved).pkg,
        )
        assertEquals(
            "com.android.settings",
            (AppNameResolver.resolveFromSentence("打开 Settings 进入 Display & touch", englishPhone)
                as AppNameResolver.Result.Resolved).pkg,
        )
        assertEquals(
            "com.tencent.mm",
            (AppNameResolver.resolveFromSentence("打开微信给爸爸发消息说今晚回家吃饭", englishPhone)
                as AppNameResolver.Result.Resolved).pkg,
        )
        assertEquals(
            "com.xunmeng.pinduoduo",
            (AppNameResolver.resolveFromSentence("去拼多多查我最近一笔订单", englishPhone)
                as AppNameResolver.Result.Resolved).pkg,
        )
        assertEquals(
            "com.jingdong.app.mall",
            (AppNameResolver.resolveFromSentence("在京东查一下 Mac mini M4 16G 的价格", englishPhone)
                as AppNameResolver.Result.Resolved).pkg,
        )
        assertEquals(
            "com.MobileTicket",
            (AppNameResolver.resolveFromSentence("用12306查明天上海到沈阳的高铁", englishPhone)
                as AppNameResolver.Result.Resolved).pkg,
        )
        // Generic-word guard: "设置" as a verb must not open Settings, and in-app setting must stay in WeChat.
        assertTrue(
            AppNameResolver.resolveFromSentence("帮我重新设置一下明天的安排", englishPhone)
                is AppNameResolver.Result.Unresolved,
        )
        assertEquals(
            "com.tencent.mm",
            (AppNameResolver.resolveFromSentence("把微信的字体设置成大号", englishPhone)
                as AppNameResolver.Result.Resolved).pkg,
        )
        // Cross-locale ownerNamedApp helper matches Chinese sentence against English launcher label.
        assertTrue(
            AppNameResolver.sentenceNamesPackage(
                sentence = "打开设置，查看字体大小",
                pkg = "com.android.settings",
                installed = englishPhone,
            ),
        )
        assertTrue(
            !AppNameResolver.sentenceNamesPackage(
                sentence = "帮我重新设置一下提醒",
                pkg = "com.android.settings",
                installed = englishPhone,
            ),
        )
    }

    @Test
    fun missingKnownAppIsDetectedForActionSentencesWithoutAffectingPureChat() {
        val partialPhone = listOf(
            AppNameResolver.InstalledApp("com.android.settings", "Settings"),
            AppNameResolver.InstalledApp("com.MobileTicket", "铁路12306"),
        )
        assertEquals(
            "com.tencent.mm" to "微信",
            AppNameResolver.resolveMissingFromSentence("打开微信，找到联系人「爸」，给他发一条消息", partialPhone),
        )
        assertEquals(
            "com.xunmeng.pinduoduo" to "拼多多",
            AppNameResolver.resolveMissingFromSentence("打开拼多多，查看我最近的订单", partialPhone),
        )
        assertEquals(
            "com.jingdong.app.mall" to "京东",
            AppNameResolver.resolveMissingFromSentence("打开京东，搜索 Mac mini M4 和 Mac mini M6", partialPhone),
        )
        // Installed app must NOT be flagged as missing.
        assertEquals(
            null,
            AppNameResolver.resolveMissingFromSentence("用12306查明天上海到沈阳的高铁", partialPhone),
        )
        // Pure Q&A mentioning an uninstalled app without action/launch cue must NOT be flagged as missing.
        assertEquals(
            null,
            AppNameResolver.resolveMissingFromSentence("微信的创始人是谁？", partialPhone),
        )
        // Multi-app comparison without single target must NOT be flagged as missing.
        assertEquals(
            null,
            AppNameResolver.resolveMissingFromSentence("比较京东和拼多多的商业模式", partialPhone),
        )
    }
}
