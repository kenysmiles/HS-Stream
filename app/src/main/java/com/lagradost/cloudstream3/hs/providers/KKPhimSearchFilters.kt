package com.lagradost.cloudstream3.hs.providers

data class KKPhimSearchFilter(
    val category: String = "",
    val country: String = "",
    val year: String = "",
    val sortField: String = "modified.time",
    val sortType: String = "desc",
    val sortLang: String = "",
)

/** Process-local filter state controlled by CloudStream's expandable search filter sheet. */
object KKPhimSearchFilters {
    @Volatile
    var current: KKPhimSearchFilter = KKPhimSearchFilter()
}
