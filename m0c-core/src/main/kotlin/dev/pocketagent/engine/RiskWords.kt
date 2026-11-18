/*
 * Portions derived from DIYgod/pinky (Apache-2.0) — the risk-button word tables.
 *
 *   Source:   https://github.com/DIYgod/pinky
 *   Commit:   288146226d4a47e57c3e24de3e1fbe9539edf6f5
 *   Files:    internal/policy/words.go (commitVerbs, commitPhrases, cjkCommitPrefixes,
 *             negativeWords, cjkNegatives, installVerbs, cjkInstallPrefixes, callWords,
 *             callPhrases, cjkCallPrefixes, settingVerbs)
 *   Licence:  Apache-2.0 — full text at third_party/pinky/LICENSE, see also NOTICE.
 *
 * Only the *data* is taken. The Go detector (tokenising, first-word rules, the six-word cap, the
 * negation pass) is deliberately not translated; [RiskLabels] implements our own, simpler rule on
 * top of these tables. Two edits of substance, both stated where they happen:
 *   - the languages Pinky groups together are split into ours ([RiskLanguage]);
 *   - its Chinese list mixes Simplified and Traditional, so the two are separate tables here;
 *   - its `cjkNegatives` table is **not** ported. Pinky drops any CJK label containing a place word, so
 *     "删除记录" (delete records) would stop being a commit — a false negative. Our legacy Chinese terms
 *     (`SensitivityRules.terms`) must keep matching exactly what they matched before, so the place list
 *     only suppresses a label that is *nothing but* place words (Latin: [negativesLatin]).
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.pocketagent.engine

/**
 * A UI language the word tables cover.
 *
 * Script decides how a label is matched: Latin and Cyrillic labels are compared as whole words (so
 * "send" never matches "sender"), Chinese/Japanese/Korean ones as prefixes after the punctuation and
 * digits are stripped (those scripts do not put spaces between words).
 */
enum class RiskLanguage {
    EN, ZH_HANS, ZH_HANT, JA, KO, ES, FR, DE, PT, IT, RU;

    /** True for the scripts that are matched by prefix rather than by word. */
    val cjk: Boolean
        get() = this == ZH_HANS || this == ZH_HANT || this == JA || this == KO
}

/**
 * The tables themselves, one list per matching rule.
 *
 * Every list is normalised up front ([RiskLabels.normalizeLabel]): lower case, no punctuation, no
 * emoji, full-width folded. Keeping the source text above the code is what lets the provenance test
 * and a human reviewer check the data without reading Go.
 */
internal object RiskWords {

    /** First words that make a label a commit ("send", "pay", "bestellen", "оформить"). */
    val verbsLatin: Set<String> = setOf(
        // English
        "send", "pay", "order", "checkout", "buy", "book", "reserve", "confirm", "submit",
        "delete", "transfer", "post", "purchase", "publish", "tweet", "donate", "subscribe",
        "withdraw", "erase", "repost", "retweet", "renew", "approve", "authorize", "authorise",
        "sell", "swap", "trade", "convert", "repay", "borrow", "lend", "stake", "unstake", "claim", "bridge",
        "redeem", "deposit", "remove", "bin", "trash",
        // Spanish / Portuguese
        "enviar", "pagar", "pedir", "ordenar", "comprar", "reservar", "confirmar", "eliminar",
        "borrar", "transferir", "publicar", "suscribirse", "suscribir", "donar", "excluir", "apagar",
        "assinar", "finalizar", "autorizar", "aprobar", "aprovar", "vender", "intercambiar", "trocar",
        "convertir", "converter", "canjear", "resgatar", "depositar", "retirar", "quitar", "remover",
        // French
        "envoyer", "payer", "commander", "acheter", "réserver", "confirmer", "supprimer",
        "transférer", "publier", "valider", "abonner", "virer", "autoriser", "approuver", "vendre",
        "échanger", "rembourser", "emprunter", "déposer", "retirer", "racheter", "enlever",
        // German
        "senden", "absenden", "bezahlen", "zahlen", "bestellen", "kaufen", "buchen", "reservieren",
        "bestätigen", "löschen", "überweisen", "posten", "veröffentlichen", "abonnieren", "zahlungspflichtig",
        "kostenpflichtig", "spenden", "abheben", "autorisieren", "genehmigen", "freigeben", "verkaufen",
        "tauschen", "umtauschen", "zurückzahlen", "tilgen", "einzahlen", "einlösen", "entfernen",
        // Italian
        "invia", "inviare", "paga", "pagare", "ordina", "acquista", "compra", "prenota", "conferma",
        "elimina", "cancella", "trasferisci", "pubblica", "abbonati", "dona", "preleva", "autorizza", "approva",
        "vendi", "vendere", "scambia", "converti", "rimborsa", "deposita", "riscatta", "rimuovi",
        // Russian
        "отправить", "оплатить", "заказать", "купить", "забронировать", "подтвердить", "удалить",
        "перевести", "опубликовать", "оформить", "подписаться", "пожертвовать", "вывести",
        "продать", "обменять", "конвертировать", "погасить", "занять", "внести", "убрать",
    )

    /** Phrases that make a label a commit when it *starts* with them. */
    val phrasesLatin: Set<String> = setOf(
        "place order", "place your order", "place my order", "check out", "complete purchase",
        "complete order", "complete payment", "complete booking", "make payment", "make a payment",
        "start subscription", "start free trial", "start trial", "sign out", "log out", "logout",
        "sign off", "remove account", "close account", "cancel subscription", "cancel order",
        "jetzt kaufen", "jetzt bestellen", "jetzt buchen", "jetzt bezahlen", "jetzt zahlen",
        "passer la commande", "passer commande", "faire un don", "se déconnecter",
        "realizar pedido", "tramitar pedido", "hacer pedido", "fazer pedido", "cerrar sesión",
        "finalizar compra", "finalizar pedido", "procedi all'acquisto", "esci dall'account",
        "оформить заказ", "выйти из аккаунта", "move to bin", "move to trash", "sell all", "top up",
        "cash out", "add funds", "send money",
    )

    /** Simplified Chinese commit prefixes (matched by prefix, not as words). */
    val cjkHans: List<String> = listOf(
        "发送", "支付", "付款", "下单", "提交", "购买", "立即购买", "立即支付", "立即下单", "结算", "去结算",
        "确认", "删除", "转账", "发布", "发表", "预订", "预约", "订购", "充值", "提现", "捐赠", "订阅", "买单",
        "抢购", "马上抢", "去支付", "去付款", "立即付款", "确认收货", "退出登录", "注销", "登出", "授权", "批准",
        "还款", "立即还款", "分期", "去分期", "立即分期", "借钱", "借款", "买入", "卖出", "赎回", "申购",
        "兑换", "闪兑", "质押", "提币", "充币", "划转", "移除", "发红包", "塞钱进红包",
    )

    /** Traditional Chinese: Pinky's `cjkCommitPrefixes` mixes both variants; split out here. */
    val cjkHant: List<String> = listOf(
        "傳送", "發送", "下單", "購買", "立即購買", "結帳", "結賬", "確認", "刪除", "轉帳", "轉賬", "發布",
        "發佈", "發表", "預訂", "預約", "訂購", "儲值", "提領", "訂閱", "登出", "授權",
        "還款", "立即還款", "借錢", "借款", "買入", "賣出", "贖回", "申購", "兌換", "閃兌", "質押", "提幣",
        "充幣", "劃轉", "發紅包", "塞錢進紅包",
    )

    /** Japanese commit prefixes. */
    val cjkJa: List<String> = listOf(
        "送信", "支払", "お支払", "注文", "ご注文", "購入", "確定", "削除", "送金", "投稿", "予約", "申し込",
        "申込", "決済", "振込", "振り込", "チェックアウト", "レジに進", "ログアウト", "退会", "寄付",
        "売却", "売る", "両替", "返済", "借入",
    )

    /** Korean commit prefixes. */
    val cjkKo: List<String> = listOf(
        "보내기", "전송", "결제", "주문", "구매", "삭제", "송금", "이체", "게시", "등록", "예약", "제출",
        "구독", "탈퇴", "로그아웃", "기부", "출금", "매도", "매수", "상환", "대출", "환전", "교환", "스왑",
    )

    /**
     * Words that name a *place* rather than an action ("Order history", "Payment methods").
     *
     * Matched against the whole label: a label that is only a place word is not a commit.
     */
    val negativesLatin: Set<String> = setOf(
        "history", "histories", "details", "detail", "status", "settings", "setting", "list",
        "summary", "tracking", "track", "info", "information", "method", "methods", "options",
        "option", "help", "faq", "policy", "policies", "terms", "receipt", "receipts", "preferences",
        "historial", "detalles", "estado", "ajustes", "métodos", "ayuda", "histórico", "detalhes",
        "historique", "détails", "paramètres", "aide", "verlauf", "einstellungen", "hilfe",
        "cronologia", "dettagli", "impostazioni", "aiuto", "история", "детали", "настройки", "помощь",
        "statut",
    )

    /** First words of install buttons in app stores and the package dialog. */
    val installVerbsLatin: Set<String> = setOf(
        "install", "get", "uninstall", "update", "reinstall", "download",
        "instalar", "obtener", "desinstalar", "actualizar", "descargar", "obter", "atualizar", "baixar",
        "installer", "obtenir", "désinstaller", "télécharger", "installieren", "laden", "deinstallieren",
        "aktualisieren", "herunterladen", "installa", "ottieni", "disinstalla", "aggiorna", "scarica",
        "установить", "получить", "обновить", "скачать", "загрузить",
    )

    val cjkInstallPrefixes: List<String> = listOf(
        "安装", "获取", "卸载", "下载", "更新", "安裝", "取得", "解除安裝", "下載",
        "インストール", "入手", "アンインストール", "アップデート", "ダウンロード",
        "설치", "받기", "제거", "업데이트", "다운로드",
    )

    /** First words of call buttons. */
    val callVerbsLatin: Set<String> = setOf(
        "call", "dial", "redial", "llamar", "appeler", "anrufen", "ligar", "chiama", "chiamare", "позвонить",
    )

    val callPhrasesLatin: Set<String> = setOf("voice call", "video call", "call back", "facetime audio", "facetime video")

    val cjkCallPrefixes: List<String> = listOf(
        "呼叫", "拨打", "撥打", "打电话", "打電話", "通话", "語音通話", "语音通话", "视频通话", "視訊通話",
        "電話をかけ", "発信", "通話", "전화 걸기", "전화걸기", "통화", "발신",
    )

    /** First words of buttons that change a setting. */
    val settingVerbsLatin: Set<String> = setOf(
        "remove", "forget", "reset", "erase", "disable", "enable", "unpair", "disconnect", "revoke",
        "turn", "clear", "restore", "factory",
    )

    /**
     * Phrases of a control that leaves this app for a web page.
     *
     * *Authored here, not ported*: Pinky has no open-url word table (it classifies by the URL it is about to
     * open). These are the labels a button carries when the only thing it does is take the owner elsewhere, so
     * the wording is kept narrow on purpose — generic "open"/"link" would make every menu item sensitive.
     */
    val openUrlPhrasesLatin: Set<String> = setOf(
        "open link", "open in browser", "open in your browser", "continue in browser", "view in browser",
        "visit site", "visit website", "go to website", "external link", "abrir enlace", "abrir en el navegador",
        "ouvrir le lien", "ouvrir dans le navigateur", "link öffnen", "im browser öffnen", "apri link",
        "apri nel browser", "открыть ссылку", "открыть в браузере", "continuar no navegador",
    )

    /** The same for the CJK scripts (authored here, see [openUrlPhrasesLatin]). */
    val cjkOpenUrlPrefixes: List<String> = listOf(
        "打开链接", "在浏览器中打开", "继续在浏览器", "前往网站", "外部链接",
        "開啟連結", "在瀏覽器中開啟", "繼續在瀏覽器", "前往網站", "外部連結",
        "リンクを開く", "ブラウザで開く", "外部リンク",
        "링크 열기", "브라우저에서 열기", "외부 링크",
    )

    /** Chinese words that act *inside* a label — "预约还款" is a repayment as much as "还款". */
    val cjkMoneyKeywords: List<String> = listOf(
        "支付", "付款", "购买", "买入", "卖出", "买单", "结算", "下单", "充值", "提现", "转账", "还款", "分期", "借钱",
        "借款", "赎回", "申购", "闪兑", "质押", "提币", "充币", "划转", "捐赠", "红包",
        "購買", "買入", "賣出", "結帳", "結賬", "儲值", "提領", "轉帳", "轉賬", "還款", "借錢", "贖回", "申購",
        "閃兌", "質押", "提幣", "充幣", "劃轉", "紅包",
        "支払", "購入", "決済", "送金", "振込", "振り込", "売却", "返済", "借入", "チャージ",
        "결제", "구매", "송금", "이체", "출금", "매도", "매수", "상환", "대출", "충전",
    )

    /** Every table, for the provenance and completeness tests. */
    fun all(): List<Collection<String>> = listOf(
        verbsLatin, phrasesLatin, cjkHans, cjkHant, cjkJa, cjkKo,
        negativesLatin, installVerbsLatin, cjkInstallPrefixes,
        callVerbsLatin, callPhrasesLatin, cjkCallPrefixes, settingVerbsLatin, cjkMoneyKeywords,
        openUrlPhrasesLatin, cjkOpenUrlPrefixes,
    )
}
