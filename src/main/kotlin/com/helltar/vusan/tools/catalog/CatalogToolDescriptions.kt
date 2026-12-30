package com.helltar.vusan.tools.catalog

internal object CatalogToolDescriptions {

    const val LOAD_TOOLS =
        "Loads the tools of one or more groups listed in `<tool_groups>`, to call in this same turn. " +
                "Loading a group twice is harmless."

    const val GROUPS =
        "Comma-separated group names, spelled exactly as `<tool_groups>` lists them, for example `youtube` or `voice_replies,scheduled_tasks`. " +
                "Name every group the task needs in one call."
}
