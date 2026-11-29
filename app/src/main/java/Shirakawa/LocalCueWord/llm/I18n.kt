package Shirakawa.LocalCueWord.llm

import java.util.Locale

/** 支持的 6 种界面语言。其它语言一律回落到英文。 */
enum class UiLang { ZH_HANS, ZH_HANT, EN, JA, KO, RU;

    companion object {
        fun of(locale: Locale): UiLang = when (locale.language) {
            "zh" -> {
                val script = locale.script
                val region = locale.country
                if (script.equals("Hant", true) || region in setOf("TW", "HK", "MO")) ZH_HANT else ZH_HANS
            }
            "ja" -> JA
            "ko" -> KO
            "ru" -> RU
            else -> EN
        }
    }
}

/**
 * 新功能（对话 / 模型库）的文字翻译。
 * 简体中文和英文写在调用处；繁体、日、韩、俄从 [I18N_TABLE]（以英文原文为键）查。
 * 查不到时：繁体回落简体，日韩俄回落英文，保证不会出现空白。
 */
object I18n {
    fun pick(zh: String, en: String, locale: Locale = Locale.getDefault()): String {
        val lang = UiLang.of(locale)
        return when (lang) {
            UiLang.ZH_HANS -> zh
            UiLang.EN -> en
            UiLang.ZH_HANT -> I18N_TABLE[en]?.get(0) ?: zh
            UiLang.JA -> I18N_TABLE[en]?.get(1) ?: en
            UiLang.KO -> I18N_TABLE[en]?.get(2) ?: en
            UiLang.RU -> I18N_TABLE[en]?.get(3) ?: en
        }
    }
}
