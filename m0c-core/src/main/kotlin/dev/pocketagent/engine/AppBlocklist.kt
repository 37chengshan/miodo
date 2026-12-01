package dev.pocketagent.engine

/**
 * Apps the agent never touches: banks, payment/wallet apps, password managers and authenticators.
 *
 * Borrowed from Pinky's default-on "blocked apps" idea (PINKY-RESEARCH.md §4); the list is ours, and every package
 * name here is one we could verify rather than guess. Sources, per entry:
 *
 *  - Chinese banks: the vendor's own store page (Xiaomi `app.mi.com`, Tencent `sj.qq.com`) or Apple's lookup, and
 *    each also appears in Pinky's `internal/policy/apps.yaml`, which documents the same check;
 *  - foreign banks and the wallet/password apps: Google Play's listing id.
 *
 * **WeChat is deliberately absent.** Messaging it is the product's main scenario, and a money transfer inside it is
 * caught by the payment words in [RiskWords] rather than by refusing the whole app.
 *
 * This is data, not logic: [AppBlocklist.blocked] is the only thing that reads it, and the engine's behaviour
 * (an empty observation, a `blocked_app` refusal) lives in `DispatchGate` and `M0cBridge`. A trailing `*` matches a
 * package prefix, which is how HSBC ships its regional apps under one family.
 */
enum class BlockedCategory {
    /** Retail banks: a transfer is the whole point of the app. */
    Bank,
    /** Securities brokerages: trading and asset transfer operations live in the app. */
    Brokerage,
    /** Payment services and wallets: same, plus stored balances. */
    Payment,
    /** Password managers and authenticators: the contents are credentials by definition. */
    Credentials,
}

/** One blocked app. [note] is the vendor, so a reviewer can re-check a name without leaving the file. */
data class BlockedApp(val pkg: String, val category: BlockedCategory, val note: String)

object AppBlocklist {

    val apps: List<BlockedApp> = listOf(
        // ---- Banks: mainland China ----
        BlockedApp("com.icbc", BlockedCategory.Bank, "工商银行"),
        BlockedApp("com.chinamworld.main", BlockedCategory.Bank, "建设银行"),
        BlockedApp("com.android.bankabc", BlockedCategory.Bank, "农业银行"),
        BlockedApp("com.chinamworld.bocmbci", BlockedCategory.Bank, "中国银行"),
        BlockedApp("cmb.pb", BlockedCategory.Bank, "招商银行"),
        BlockedApp("com.bankcomm.Bankcomm", BlockedCategory.Bank, "交通银行"),
        BlockedApp("com.yitong.mbank.psbc", BlockedCategory.Bank, "邮储银行"),
        BlockedApp("cn.com.spdb.mobilebank.per", BlockedCategory.Bank, "浦发银行"),
        BlockedApp("com.ecitic.bank.mobile", BlockedCategory.Bank, "中信银行"),
        BlockedApp("com.pingan.paces.ccms", BlockedCategory.Bank, "平安银行"),
        BlockedApp("com.cib.cibmb", BlockedCategory.Bank, "兴业银行"),
        BlockedApp("cn.com.cmbc.newmbank", BlockedCategory.Bank, "民生银行"),
        BlockedApp("com.cebbank.mobile.cemb", BlockedCategory.Bank, "光大银行"),
        BlockedApp("com.hxb.mobile.client", BlockedCategory.Bank, "华夏银行"),
        BlockedApp("com.cgbchina.xpt", BlockedCategory.Bank, "广发银行"),
        // Internet banks & regional city commercial banks
        BlockedApp("com.webank.wemoney", BlockedCategory.Bank, "微众银行"),
        BlockedApp("com.mybank.android.phone", BlockedCategory.Bank, "网商银行"),
        BlockedApp("com.bankofbeijing.mobilebanking", BlockedCategory.Bank, "北京银行"),
        BlockedApp("cn.com.shbank.mper", BlockedCategory.Bank, "上海银行"),
        BlockedApp("cn.jsb.china", BlockedCategory.Bank, "江苏银行"),
        BlockedApp("com.nbbank", BlockedCategory.Bank, "宁波银行"),
        BlockedApp("cn.com.njcb.android.mobilebank", BlockedCategory.Bank, "南京银行"),

        // ---- Banks: abroad ----
        // Chase's Android id is the `.sig.android` variant (checked on Google Play and NowSecure's package index);
        // a bare `com.chase` is not what the app installs as, so a prefix covers the family either way.
        BlockedApp("com.chase.*", BlockedCategory.Bank, "Chase"),
        BlockedApp("com.infonow.bofa", BlockedCategory.Bank, "Bank of America"),
        BlockedApp("com.wf.wellsfargomobile", BlockedCategory.Bank, "Wells Fargo"),
        // HSBC ships one app per region; the family prefix covers them without listing each.
        BlockedApp("com.hsbc.*", BlockedCategory.Bank, "HSBC (regional apps)"),
        BlockedApp("com.citi.citimobile", BlockedCategory.Bank, "Citi"),

        // ---- Payments, brokerages and wallets ----
        BlockedApp("com.eg.android.AlipayGphone", BlockedCategory.Payment, "支付宝"),
        BlockedApp("com.unionpay", BlockedCategory.Payment, "云闪付"),
        BlockedApp("com.paypal.android.p2pmobile", BlockedCategory.Payment, "PayPal"),
        BlockedApp("com.venmo", BlockedCategory.Payment, "Venmo"),
        BlockedApp("com.squareup.cash", BlockedCategory.Payment, "Cash App"),
        BlockedApp("com.google.android.apps.walletnfcrel", BlockedCategory.Payment, "Google Wallet"),
        BlockedApp("com.samsung.android.spay", BlockedCategory.Payment, "Samsung Wallet"),
        // OEM wallets
        BlockedApp("com.vivo.wallet", BlockedCategory.Payment, "vivo钱包"),
        BlockedApp("com.mipay.wallet", BlockedCategory.Payment, "小米钱包"),
        BlockedApp("com.huawei.wallet", BlockedCategory.Payment, "华为钱包"),
        BlockedApp("com.finshell.wallet", BlockedCategory.Payment, "OPPO钱包"),
        BlockedApp("com.heytap.wallet", BlockedCategory.Payment, "欢太钱包"),
        BlockedApp("com.coloros.wallet", BlockedCategory.Payment, "ColorOS钱包"),
        BlockedApp("com.hihonor.wallet", BlockedCategory.Payment, "荣耀钱包"),
        // Securities / brokerages
        BlockedApp("com.hexin.plat.android", BlockedCategory.Brokerage, "同花顺"),
        BlockedApp("com.eastmoney.android.berlin", BlockedCategory.Brokerage, "东方财富"),
        BlockedApp("com.lphtsccft", BlockedCategory.Brokerage, "涨乐财富通"),
        BlockedApp("com.zxscnew", BlockedCategory.Brokerage, "中信证券信e投"),
        BlockedApp("com.guotai.dazhihui", BlockedCategory.Brokerage, "国泰君安君弘"),
        // 数字人民币 is deliberately absent: we could not find one package id we could verify (its distribution is
        // regional and store listings disagree), and a guessed id would never match the real app anyway.

        // ---- Password managers and authenticators ----
        BlockedApp("com.onepassword.android", BlockedCategory.Credentials, "1Password"),
        BlockedApp("com.x8bit.bitwarden", BlockedCategory.Credentials, "Bitwarden"),
        BlockedApp("com.lastpass.lpandroid", BlockedCategory.Credentials, "LastPass"),
        BlockedApp("com.dashlane", BlockedCategory.Credentials, "Dashlane"),
        // KeePassDX's Play id is the `.free` flavour (the paid unlock is an in-app purchase, not another package).
        BlockedApp("com.kunzisoft.keepass.free", BlockedCategory.Credentials, "KeePassDX"),
        BlockedApp("proton.android.pass", BlockedCategory.Credentials, "Proton Pass"),
        BlockedApp("com.google.android.apps.authenticator2", BlockedCategory.Credentials, "Google Authenticator"),
        BlockedApp("com.azure.authenticator", BlockedCategory.Credentials, "Microsoft Authenticator"),
        BlockedApp("com.authy.authy", BlockedCategory.Credentials, "Authy"),
    )

    /**
     * Whether [pkg] is on the list. A trailing `*` in an entry is a prefix match, so `com.hsbc.*` covers
     * `com.hsbc.hsbcukmobilebanking` without enumerating every region.
     */
    fun blocked(pkg: String?): Boolean {
        val id = pkg?.trim().orEmpty()
        if (id.isEmpty()) return false
        return apps.any { entry ->
            if (entry.pkg.endsWith("*")) id.startsWith(entry.pkg.dropLast(1)) else id == entry.pkg
        }
    }

    /** The category of [pkg], or null when it is not blocked. Used for the words the owner is shown. */
    fun categoryOf(pkg: String?): BlockedCategory? {
        val id = pkg?.trim().orEmpty()
        if (id.isEmpty()) return null
        return apps.firstOrNull { entry ->
            if (entry.pkg.endsWith("*")) id.startsWith(entry.pkg.dropLast(1)) else id == entry.pkg
        }?.category
    }
}
