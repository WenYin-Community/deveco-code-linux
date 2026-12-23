package org.deveco.code.skill.market

import com.intellij.util.messages.Topic

/**
 * Published whenever the market's on-disk state changed outside the open
 * settings page; the open market tab refreshes, dropped otherwise.
 */
val SKILL_MARKET_TOPIC: Topic<SkillMarketListener> = Topic.create("SkillMarketChanged", SkillMarketListener::class.java)

fun interface SkillMarketListener {
    fun onMarketStateChanged()
}
