package com.helltar.vusan.tools.tavily

internal object TavilyToolDescriptions {

    const val WEB_SEARCH =
        "Search the web for up-to-date information on any topic, event, person, or question. " +
                "Use it whenever the user asks about recent news, facts, or anything that needs a live check. " +
                "Each result is a short excerpt, a few hundred characters at most: when the answer depends on the details, read the page with `extractPageContent`."

    const val WEB_SEARCH_QUERY =
        "Search query — a concise phrase or question."

    const val WEB_SEARCH_MAX_RESULTS =
        "Number of results to return, from 1 to 10. " +
                "Prefer 3 to 5."

    const val WEB_SEARCH_TOPIC =
        "Search category. " +
                "Use `general` for default web search, `news` for current events / breaking stories / recent articles, `finance` for stock prices, markets, crypto, economic data. " +
                "Defaults to `general`."

    const val WEB_SEARCH_TIME_RANGE =
        "Time window for results. " +
                "Allowed values: `day`, `week`, `month`, `year`. " +
                """Use when the user asks about something time-sensitive ("recent", "today", "this week", "latest"). """ +
                "Leave empty for no time filter."

    const val SEARCH_IMAGES =
        "Search the web for images and send them to the chat. " +
                """Use when the user asks to show, send, or find a picture/photo of something — for example "show me a photo of the Eiffel Tower", "send a BMW X6 picture", "find a red panda photo". """ +
                "Use this for static images, including anime art or character pictures; for animated ones use `searchGifs` from the `gifs` group. " +
                "Several images go as one album. " +
                "Each call sends an album of its own, so do not call again just to top up a short one: say how many were sent and offer a second album. " +
                "The result describes the photos where the provider did; for a detail it does not give, look with `describeImage`."

    const val SEARCH_IMAGES_QUERY =
        "Image search query — a concise descriptive phrase, e.g. `BMW X6`, `Eiffel Tower at night`, `red panda`."

    const val SEARCH_IMAGES_MAX_RESULTS =
        "How many images to send, from 1 to 10. " +
                "Prefer 3 to 5: a call yields about 5 whatever is asked, and the result says how many were sent."

    const val SEARCH_IMAGES_SEND =
        "`true`, the default, sends them; `false` keeps them under their labels for a later call instead."

    const val SEARCH_IMAGES_SPOILER =
        "`true` blurs them until tapped, for a reveal, a punchline or what the user asked to hide."

    const val EXTRACT_PAGE_CONTENT =
        "Fetch and extract the full text content of a web page by URL into your own context, through a service that renders the page first. " +
                "This is the default page reader — use it to read a search result in full, to answer or summarize a page the user linked, or to quote it. " +
                "When it fails, comes back empty or cuts a long page short, `readPage` reads the same address directly and continues a long page in parts. " +
                "This tool sends nothing to the user. " +
                "Use `downloadFile` from the `file_transfers` group instead when the user asks to download, save, or receive the link itself, and for PDFs, archives, images, and other non-text targets whose text this tool cannot extract."

    const val EXTRACT_PAGE_URL =
        "The full URL of the page to extract content from, e.g. `https://example.com/article`."
}
