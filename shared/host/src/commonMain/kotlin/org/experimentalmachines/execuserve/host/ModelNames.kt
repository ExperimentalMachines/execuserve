package org.experimentalmachines.execuserve.host

import org.experimentalmachines.execuserve.engine.ModelEntry

/** How a console orders installed models. What each is called is the catalog's `BuildName`. */
object ModelNames {
    /** Models in memory first, then the default, then the rest in the order given. */
    fun hostedOrder(installed: List<ModelEntry>, resident: Set<String>, defaultModel: String?): List<ModelEntry> =
        installed.sortedWith(compareByDescending<ModelEntry> { it.id in resident }.thenByDescending { it.id == defaultModel })
}
