package dev.sherry.wcs.features.items.moments

import dev.sherry.wcs.R
import dev.sherry.wcs.dexkit.abc.IResolveDex
import dev.sherry.wcs.dexkit.dsl.dexMethod
import dev.sherry.wcs.features.core.FeatureCategoryIds
import dev.sherry.wcs.features.core.SwitchFeature

object DisableMomentsFolding : SwitchFeature(), IResolveDex {
    override val technicalId = "禁用朋友圈折叠"
    override val nameRes = R.string.feature_disable_moments_folding_name
    override val categoryIds = listOf(FeatureCategoryIds.MOMENTS)
    override val descriptionRes = R.string.feature_disable_moments_folding_description

    private val methodGetExperiment by dexMethod {
        matcher {
            returnType("java.lang.String")
            paramTypes(String::class.java, String::class.java, Boolean::class.javaPrimitiveType)
            usingEqStrings("V2GetExpt result[%s] exptId[%d] key[%s] defStr[%s] cost[%d]")
        }
    }

    override fun onEnable() {
        methodGetExperiment.hookBefore {
            if (args[0] == "clicfg_sns_ws_un_fold_total_switch") result = "1"
        }
    }
}
