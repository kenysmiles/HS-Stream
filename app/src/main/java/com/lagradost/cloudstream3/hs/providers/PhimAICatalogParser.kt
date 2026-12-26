package com.lagradost.cloudstream3.hs.providers

import org.json.JSONObject
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Deterministic Kotlin port of `PhimAICatalogParser.php`, mirroring `daoanhtong.com`
 * categories, regex classification, series grouping, and slug generation byte-for-byte.
 */
object PhimAICatalogParser {
    const val PROVIDER = "phimai"
    const val PROVIDER_ID = "builtin://hs-stream/phimai"
    const val API_NAME = "PHIM AI"
    const val DEFAULT_ORIGIN = "https://daoanhtong.com"

    data class CategoryDef(
        val id: String,
        val label: String,
        val chipLabel: String,
    )

    data class VideoItem(
        val id: String,
        val title: String,
        val channelName: String,
        val channelId: String,
        val timestamp: Long,
        val description: String,
        val thumbnail: String,
        val seriesGroup: String,
        val episodeLabel: String,
        val fbLink: String,
        val ytLink: String,
    )

    data class EpisodeEntry(
        val id: String,
        val label: String,
        val number: Int,
        val fbUrl: String?,
        val ytId: String?,
        val channelName: String,
        val timestamp: Long,
    )

    data class SeriesEntry(
        val slug: String,
        val title: String,
        val channelName: String,
        val description: String,
        val posterUrl: String,
        val isFull: Boolean,
        val lastUpdated: Long,
        val year: Int?,
        val episodeCount: Int,
        val latestEpisodeLabel: String,
        val episodeBadge: String,
        val genres: Set<String>,
        val displayGenreLabels: List<String>,
        val fbEpisodes: List<EpisodeEntry>,
        val ytGroups: Map<String, List<EpisodeEntry>>,
        val baseViews: Long = 0L,
        val rating: Double = 9.6,
    ) {
        val hasFb: Boolean get() = fbEpisodes.isNotEmpty()
    }

    data class RankedSeries(
        val rank: Int,
        val entry: SeriesEntry,
        val periodViews: Long,
        val viewsFormatted: String,
        val trend: String,
        val trendSteps: Int,
    )

    data class PeriodMeta(
        val period: String,
        val tabLabel: String,
        val key: String,
        val label: String,
        val weekKey: String,
        val monthKey: String,
        val yearKey: String,
    )

    data class SeriesOverride(
        val coverUrl: String,
        val isFull: Boolean,
    )

    /** Exact 20 categories from `daoanhtong.com` (`Qn`). */
    val CATEGORIES: List<CategoryDef> = listOf(
        CategoryDef("all", "Tất cả", "Tất cả"),
        CategoryDef("full", "Hoàn Thành", "Hoàn Thành (FULL)"),
        CategoryDef("nu_chinh", "Nữ Chính", "Nữ Chính"),
        CategoryDef("nam_chinh", "Nam Chính", "Nam Chính"),
        CategoryDef("tu_tien", "Tu Tiên", "Tu Tiên"),
        CategoryDef("hai_huoc", "Hài Hước", "Hài Hước"),
        CategoryDef("xuyen_khong", "Xuyên Không", "Xuyên Không"),
        CategoryDef("main_co_nao", "Main Có Não", "Main Có Não"),
        CategoryDef("va_mat", "Vả Mặt", "Vả Mặt"),
        CategoryDef("tinh_cam", "Tình Cảm", "Tình Cảm"),
        CategoryDef("he_thong", "Hệ Thống", "Hệ Thống"),
        CategoryDef("nghich_tap", "Nghịch Tập", "Nghịch Tập"),
        CategoryDef("hien_dai", "Hiện Đại", "Hiện Đại"),
        CategoryDef("do_thi_di_nang", "Đô Thị Dị Năng", "Đô Thị Dị Năng"),
        CategoryDef("vo_dich_luu", "Vô Địch Lưu", "Vô Địch Lưu"),
        CategoryDef("xuyen_thu", "Xuyên Thư", "Xuyên Thư"),
        CategoryDef("trong_sinh", "Trọng Sinh", "Trọng Sinh"),
        CategoryDef("mat_the", "Mạt Thế", "Mạt Thế"),
        CategoryDef("co_dai", "Cổ Đại & Quân Sự", "Cổ Đại & Quân Sự"),
        CategoryDef("lam_ruong", "Làm Ruộng & Kinh Doanh", "Làm Ruộng & Làm Giàu"),
    )

    private val CATEGORY_LABELS: Map<String, String> = CATEGORIES.associate { it.id to it.label }

    val BXH_PERIODS: List<String> = listOf("week", "month", "year")

    private val BXH_CATEGORY_LABELS: Map<String, String> = mapOf(
        "bxh" to "Bảng Xếp Hạng",
        "bxh_week" to "BXH Theo Tuần",
        "bxh_month" to "BXH Theo Tháng",
        "bxh_year" to "BXH Theo Năm",
    )

    private val GENRE_DISPLAY_PRIORITY = listOf(
        "tu_tien",
        "xuyen_khong",
        "he_thong",
        "main_co_nao",
        "trong_sinh",
        "xuyen_thu",
        "mat_the",
        "do_thi_di_nang",
        "hai_huoc",
        "tinh_cam",
        "va_mat",
        "nghich_tap",
        "vo_dich_luu",
        "co_dai",
        "lam_ruong",
        "nu_chinh",
    )

    private val NU_CHINH_REGEX = Regex(
        """nữ\s*chính|nữ\s*phụ|nữ\s*pháo\s*hôi|ác\s*nữ|tiểu\s*sư\s*muội|vương\s*phi|hoàng\s*hậu|quý\s*phi|công\s*chúa|quận\s*chúa|tiểu\s*thư|phu\s*nhân|nàng|cô\s*vợ|mẹ\s*kế|nông\s*phụ|thái\s*tử\s*phi|tội\s*thê|cung\s*nữ|thứ\s*nữ|đích\s*nữ|tẩu\s*tẩu|chồng|phu\s*quân|gả\s*cho|bà\s*mẹ|nữ\s*đế|nữ\s*cải\s*trang""",
        setOf(RegexOption.IGNORE_CASE),
    )

    private val NAM_CHINH_EXPLICIT_REGEX = Regex(
        """nam\s*chính|hoàng\s*tử|thế\s*tử|huyện\s*lệnh|công\s*tử|thiếu\s*gia|tướng\s*quân|phò\s*mã|quốc\s*sư|tể\s*tướng|thừa\s*tướng|bá\s*chủ|tam\s*quốc|lữ\s*bố|tào\s*tháo|lưu\s*bị|gia\s*cát|hạng\s*vũ|tần\s*thủy\s*hoàng|cẩm\s*y\s*vệ|sư\s*tôn|lão\s*tổ""",
        setOf(RegexOption.IGNORE_CASE),
    )

    private val GENRE_REGEXES: List<Pair<String, Regex>> = listOf(
        "tu_tien" to Regex("""tu\s*tiên|tiên\s*hiệp|linh\s*căn|nguyên\s*anh|kim\s*đan|trúc\s*cơ|thành\s*tiên|ma\s*tôn|ma\s*vực|ma\s*giáo|ma\s*tộc|kiếm\s*tiên|kiếm\s*tôn|tông\s*môn|sư\s*tôn|sư\s*tổ|lão\s*tổ|độ\s*kiếp|thiên\s*đạo|chư\s*thiên|thần\s*hào|thánh\s*nhân|phàm\s*nhân|trường\s*sinh|linh\s*khí|đan\s*dược|tạp\s*dịch|cấm\s*địa|thiên\s*kiêu|đạo\s*quân|tiên\s*đế""", RegexOption.IGNORE_CASE),
        "hai_huoc" to Regex("""hài|tấu\s*hề|tấu\s*hài|cười|lầy|bựa|ngốc|ăn\s*hại|phá\s*gia|nằm\s*thẳng|lười|bợm\s*nhậu|chết\s*dở|dở\s*khóc|hóng\s*chuyện|mỏ\s*hỗn|lắm\s*lời|ngạo\s*kiều|trêu|cà\s*khịa|oan\s*gia""", RegexOption.IGNORE_CASE),
        "xuyen_khong" to Regex("""xuyên\s*không|vừa\s*xuyên|xuyên\s*về|xuyên\s*qua|xuyên\s*thành|xuyên\s*đến|xuyên\s*vào""", RegexOption.IGNORE_CASE),
        "main_co_nao" to Regex("""mưu\s*sĩ|mưu\s*quyền|quyền\s*mưu|iq|khoa\s*học|công\s*nghiệp|chế\s*tạo|phá\s*án|thao\s*túng|kế\s*sách|quân\s*sư|gia\s*cát|tư\s*mã|thừa\s*tướng|tể\s*tướng|quốc\s*sư|khoa\s*cử|trạng\s*nguyên|thám\s*hoa|huyện\s*lệnh|thương\s*chiến|kinh\s*doanh|y\s*thuật|bác\s*sĩ|đặc\s*công|đặc\s*nhiệm|lật\s*ngược\s*thế\s*cờ|công\s*tâm""", RegexOption.IGNORE_CASE),
        "va_mat" to Regex("""vả\s*mặt|báo\s*thù|trả\s*thù|trả\s*giá|hối\s*hận|lật\s*kèo|phế\s*truất|ruồng\s*bỏ|hắt\s*hủi|khinh\s*bỉ|nhục\s*mạ|từ\s*hôn|hủy\s*hôn|cầu\s*xin|quỳ\s*lạy|ngược\s*đãi|cướp|đoạt|phản\s*bội|đuổi\s*ra|đòi\s*lại\s*công\s*đạo""", RegexOption.IGNORE_CASE),
        "tinh_cam" to Regex("""tình\s*cảm|ngôn\s*tình|cưng\s*chiều|sủng|yêu\s*thầm|yêu\s*thương|kết\s*hôn|động\s*phòng|phu\s*quân|vợ\s*chồng|cưới|thanh\s*mai\s*trúc\s*mã|rung\s*động|động\s*tâm|tranh\s*sủng|tơ\s*tưởng|nhịp\s*tim|sưởi\s*ấm|đào\s*hoa|mỹ\s*nhân|nhân\s*duyên|hôn\s*ước|hoán\s*hôn""", RegexOption.IGNORE_CASE),
        "he_thong" to Regex("""hệ\s*thống|thức\s*tỉnh|kích\s*hoạt|điểm\s*danh|hoàn\s*trả|đấu\s*giá|hack|cheat|nâng\s*cấp|vạn\s*lần|trăm\s*lần|tỷ\s*lần""", RegexOption.IGNORE_CASE),
        "nghich_tap" to Regex("""nghịch\s*tập|phế\s*vật|ăn\s*mày|tạp\s*dịch|lưu\s*đày|tử\s*tù|nô\s*tài|tân\s*binh|tiểu\s*tốt|ở\s*rể|con\s*ghẻ|nghèo|trắng\s*tay|lật\s*kèo|quật\s*khởi|trỗi\s*dậy|trổi\s*dậy|từ\s*kẻ|bị\s*ép""", RegexOption.IGNORE_CASE),
        "hien_dai" to Regex("""hiện\s*đại|đô\s*thị|thập\s*niên|198\d|197\d|tổng\s*tài|học\s*đường|nam\s*sinh|sinh\s*viên|thế\s*kỷ\s*21|bốc\s*vác|giao\s*đồ\s*ăn|xe\s*máy|tủ\s*lạnh|nhịp\s*tim|yêu\s*thầm|mất\s*trí\s*nhớ|tập\s*đoàn|tỷ\s*phú|đại\s*gia""", RegexOption.IGNORE_CASE),
        "do_thi_di_nang" to Regex("""dị\s*năng|cao\s*võ|cao\s*vũ|võ\s*giả|toàn\s*hệ|nhìn\s*thấu|đọc\s*tâm|tiếng\s*lòng|tiên\s*tri|tuổi\s*thọ|thần\s*hào|học\s*đường|người\s*chơi|trò\s*chơi|bí\s*cảnh|thức\s*tỉnh\s*năng\s*lực|mắt\s*thần""", RegexOption.IGNORE_CASE),
        "vo_dich_luu" to Regex("""vô\s*địch|bá\s*đạo|nghiền\s*ép|trấn\s*áp|chí\s*tôn|thiên\s*cổ\s*nhất\s*đế|chiến\s*thần|kiếm\s*tôn|ma\s*tôn|tiên\s*đế|lão\s*tổ|một\s*kiếm|quét\s*sạch|bất\s*khả\s*chiến\s*bại|xưng\s*bá|xưng\s*đế|đỉnh\s*cấp|tuyệt\s*thế|chúa\s*tể""", RegexOption.IGNORE_CASE),
        "xuyen_thu" to Regex("""xuyên\s*thư|tiểu\s*thuyết|xuyên\s*vào\s*sách|phản\s*diện|pháo\s*hôi|nữ\s*phụ|nam\s*phụ|cốt\s*truyện|thiết\s*lập|túc\s*chủ|công\s*lược|kịch\s*bản""", RegexOption.IGNORE_CASE),
        "trong_sinh" to Regex("""trọng\s*sinh|trùng\s*sinh|sống\s*lại|kiếp\s*trước|luân\s*hồi|100\s*kiếp|làm\s*lại\s*cuộc\s*đời|quay\s*về\s*năm""", RegexOption.IGNORE_CASE),
        "mat_the" to Regex("""mạt\s*thế|tận\s*thế|zombie|xác\s*sống|sinh\s*tồn|thiên\s*tai|chạy\s*nạn|nạn\s*đói|virus|dịch\s*bệnh|đấu\s*trường\s*sinh\s*tồn|đảo\s*hoang""", RegexOption.IGNORE_CASE),
        "co_dai" to Regex("""cổ\s*đại|triều\s*đình|hoàng\s*đế|vương\s*gia|vương\s*triều|đại\s*đường|đại\s*minh|đại\s*tần|đại\s*tống|đại\s*hán|tam\s*quốc|huyện\s*lệnh|cẩm\s*y\s*vệ|thái\s*giám|thâm\s*cung|biên\s*ải|tòng\s*quân|chiến\s*trường|lương\s*sơn|thủy\s*hử""", RegexOption.IGNORE_CASE),
        "lam_ruong" to Regex("""làm\s*ruộng|khai\s*hoang|làm\s*giàu|buôn\s*bán|nấu\s*rượu|trồng\s*khoai|bán\s*mì|xây\s*dựng|thương\s*chiến|kỹ\s*sư|công\s*nghiệp\s*hóa|huyện\s*nghèo|vùng\s*đất\s*chết|săn\s*bắn""", RegexOption.IGNORE_CASE),
    )

    private val GLOBAL_CATEGORY_MAP = mapOf(
        "co-trang" to "co_dai",
        "than-thoai" to "tu_tien",
        "hai-huoc" to "hai_huoc",
        "tinh-cam" to "tinh_cam",
        "vien-tuong" to "mat_the",
        "khoa-hoc" to "mat_the",
        "hanh-dong" to "vo_dich_luu",
        "vo-thuat" to "vo_dich_luu",
        "chien-tranh" to "co_dai",
        "hoc-duong" to "hien_dai",
        "phieu-luu" to "xuyen_khong",
        "chinh-kich" to "main_co_nao",
        "tam-ly" to "main_co_nao",
    )

    private val COMBINING_MARKS = Regex("\\p{Mn}+")
    private val NON_ALNUM_DASH = Regex("[^a-z0-9]+")
    private val NON_ALNUM_ANY = Regex("[^a-zA-Z0-9]+")
    private val YT_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
    private val FB_CUSTOM_ID_REGEX = Regex("""^custom_fb_.*?(\d{8,25})$""")
    private val FB_VIDEO_ID_REGEX = Regex("""(?:[?&]v=|/(?:reel|videos)/)(\d{8,25})""")
    private val YT_URL_ID_REGEX = Regex("""(?:v=|youtu\.be/|/embed/)([A-Za-z0-9_-]{11})""")
    private val FULL_CUE_REGEX = Regex("""\bfull\b|trọn\s*bộ|\bend\b|(?:phần|tập|mùa)\s*cuối""", RegexOption.IGNORE_CASE)
    private val EMOJI_REGEX = Regex("""[\u2600-\u27BF\uFE0F]|[\uD83C-\uDBFF][\uDC00-\uDFFF]""")
    private val NOISE_BRACKET_SQ = Regex("""\[[^\]]*(?:full|hd|4k|3d|2d|rmk|audio|trọn\s*bộ|bản\s*đẹp|bản\s*tm|up\s*lại|thuyết\s*minh|vietsub|lồng\s*tiếng|end|cuối|hết|hoàn|nâu|mễ\s*lạc|tiểu\s*hồ|bụt\s*mê|myhope|lan\s*anh|2\s*bee|hajiyue)[^\]]*]""", RegexOption.IGNORE_CASE)
    private val NOISE_BRACKET_PAREN = Regex("""\([^)]*(?:full|hd|4k|3d|2d|rmk|audio|trọn\s*bộ|bản\s*đẹp|bản\s*tm|up\s*lại|thuyết\s*minh|vietsub|lồng\s*tiếng|end|cuối|hết|hoàn|nâu|mễ\s*lạc|tiểu\s*hồ|bụt\s*mê|myhope|lan\s*anh|2\s*bee|hajiyue)[^)]*\)""", RegexOption.IGNORE_CASE)
    private val LEAD_FULL_REGEX = Regex("""^(?:(?:xem\s*)?full(?:\s*\d+\s*(?:h|giờ|tiếng))?(?:\s*(?:ss?|p\.?)\s*\d+(?:\s*[-–—+&]\s*\d+)?)?|trọn\s*bộ|bản\s*phim|bản\s*đẹp|thỏa\s*mãn|\d+\s*(?:h|giờ|tiếng)(?:\s*\d+\s*(?:p|phút))?)\s*[-–—|:·•┃]+\s*""", RegexOption.IGNORE_CASE)
    private val LEAD_PART_REGEX = Regex("""^(?:phần|phân|mùa|season|ss|tập|episode|ep|part|p\.?|s|t)\s*(?:\d+(?:\.\d+)?|cuối|end|kết)(?:\s*(?:[-–—+&]|phần|mùa|tập|ep|part|p\.?|s|t)\s*(?:\d+(?:\.\d+)?|end|cuối|kết|hết|full))*\s*[-–—|:·•┃]+\s*""", RegexOption.IGNORE_CASE)
    private val LEAD_CHANNEL_REGEX = Regex("""^(?:nâu\s*review|nâu\s*tv|nautv\d*|mễ\s*lạc\s*review|tiểu\s*hồ\s*review|tiểu\s*sói\s*hajiyue|hajiyue|bụt\s*mê\s*phim|myhope|my\s*hope|lan\s*anh\s*tv|2\s*bee\s*[-–—]?\s*true\s*honey|review\s*phim|tóm\s*tắt\s*phim|hoạt\s*hình\s*3d|anime\s*3d|siêu\s*phẩm|cực\s*phẩm)\s*[-–—|:·•!]+\s*""", RegexOption.IGNORE_CASE)
    private val TRAIL_PART_REGEX = Regex("""\s*[-–—|:·•!(\[]+\s*(?:full\s*)?(?:phần|mùa|season|ss|tập|episode|ep|part|chương|vol|p\.?|s)\s*(?:\d+(?:\.\d+)?|cuối|end|kết)(?:\s*[-–—+&]\s*(?:phần|mùa|tập|ep|part|p\.?|s)?\s*(?:\d+(?:\.\d+)?|end|cuối|kết|hết|full))*(?:\s*(?:tạm|rmk|audio|full|end|cuối|kết|hết))?\s*[)\]]?\s*$""", RegexOption.IGNORE_CASE)
    private val TRAIL_NOISE_REGEX = Regex("""\s*(?:[-–—|:,]+\s*)?(?:full|end|cuối|kết|hết|trọn\s*bộ|bản\s*đẹp|rmk|audio|nâu\s*tv|nâu\s*review|myhope|lan\s*anh\s*tv|2\s*bee\s*[-–—]?\s*true\s*honey|tiểu\s*sói\s*hajiyue|hajiyue)\s*$""", RegexOption.IGNORE_CASE)
    private val NOISE_SEG_REGEX = Regex("""^(?:(?:full|trọn\s*bộ|tron\s*bo|end|cuối|hết|hoàn|hd|4k|3d|2d|rmk|audio|thuyết\s*minh|vietsub|lồng\s*tiếng|phần|phan|mùa|mua|season|ss|tập|tap|ep|part|p|s|t|\d+[hp]?|nâu\s*tv|nâu\s*review|mễ\s*lạc\s*review|tiểu\s*hồ\s*review|bụt\s*mê\s*phim|myhope|lan\s*anh\s*tv|2\s*bee|true\s*honey|tiểu\s*sói\s*hajiyue|hajiyue|\s)+)$""", RegexOption.IGNORE_CASE)

    fun resolveCategorySlug(raw: String?): String {
        val clean = raw.orEmpty().trim().lowercase(Locale.ROOT)
        if (clean.isEmpty() || clean == "all") return "all"
        GLOBAL_CATEGORY_MAP[clean]?.let { return it }
        val underscore = clean.replace('-', '_')
        if (underscore in BXH_CATEGORY_LABELS) return underscore
        if (clean in CATEGORY_LABELS) return clean
        return if (underscore in CATEGORY_LABELS) underscore else "all"
    }

    fun isBxhCategory(categoryId: String): Boolean = categoryId in BXH_CATEGORY_LABELS

    fun categoryLabel(categoryId: String): String =
        BXH_CATEGORY_LABELS[categoryId] ?: CATEGORY_LABELS[categoryId] ?: "Tất cả"

    fun foldText(value: String): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return ""
        val decomposed = Normalizer.normalize(trimmed, Normalizer.Form.NFD)
        return COMBINING_MARKS.replace(decomposed, "")
            .replace('đ', 'd')
            .replace('Đ', 'd')
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\s]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun slugFromBaseName(baseName: String, fallbackVideoId: String = ""): String {
        val trimmed = baseName.trim()
        var slug = if (trimmed.isNotEmpty()) {
            val decomposed = Normalizer.normalize(trimmed, Normalizer.Form.NFD)
            COMBINING_MARKS.replace(decomposed, "")
                .replace('đ', 'd')
                .replace('Đ', 'd')
                .lowercase(Locale.ROOT)
                .replace(NON_ALNUM_DASH, "-")
                .trim('-')
        } else {
            ""
        }

        if (slug.isEmpty()) {
            val fb = fallbackVideoId.replace(NON_ALNUM_ANY, "-").trim('-').lowercase(Locale.ROOT)
            slug = "phim-" + fb.ifEmpty { md5Hex(trimmed).take(8) }
        }

        if (slug.length > 96) {
            slug = slug.substring(0, 88).trimEnd('-') + "-" + md5Hex(slug).take(7)
        }
        return slug
    }

    fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (b in digest) {
                append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF))
            }
        }
    }

    fun classifyGenres(
        baseName: String,
        description: String,
        episodeTitles: List<String>,
        channelName: String,
        isFull: Boolean,
    ): Set<String> {
        val genres = LinkedHashSet<String>()
        if (isFull) genres.add("full")

        val hay = buildString {
            append(baseName).append(' ').append(description)
            for (t in episodeTitles) append(' ').append(t)
        }.lowercase(Locale.ROOT)
        val chan = channelName.trim().lowercase(Locale.ROOT)

        val isNuChinh = NU_CHINH_REGEX.containsMatchIn(hay) ||
            "bụt mê phim" in chan ||
            "myhope" in chan
        if (isNuChinh) genres.add("nu_chinh")
        if (!isNuChinh || NAM_CHINH_EXPLICIT_REGEX.containsMatchIn(hay)) genres.add("nam_chinh")

        for ((gid, regex) in GENRE_REGEXES) {
            if (regex.containsMatchIn(hay)) genres.add(gid)
        }
        return genres
    }

    fun topDisplayGenreLabels(genres: Set<String>, limit: Int = 2): List<String> {
        val out = mutableListOf<String>()
        for (gid in GENRE_DISPLAY_PRIORITY) {
            if (gid in genres) {
                CATEGORY_LABELS[gid]?.let { out.add(it) }
                if (out.size >= limit) break
            }
        }
        return out
    }

    fun extractBaseName(seriesGroup: String, title: String): String {
        val grp = seriesGroup.trim()
        if (grp.isNotEmpty()) return grp
        val raw = title.trim()
        if (raw.isEmpty()) return "Phim Chưa Đặt Tên"

        var clean = EMOJI_REGEX.replace(raw, " ")
        clean = NOISE_BRACKET_SQ.replace(clean, " ")
        clean = NOISE_BRACKET_PAREN.replace(clean, " ")
        clean = LEAD_FULL_REGEX.replace(clean, "")
        clean = LEAD_PART_REGEX.replace(clean, "")
        clean = LEAD_CHANNEL_REGEX.replace(clean, "")

        val segments = clean.split(Regex("[|┃]")).map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.isNotEmpty()) {
            val picked = segments.firstOrNull { !isNoiseSegment(it) }
            if (picked != null) clean = picked
        }

        repeat(2) {
            val next = TRAIL_PART_REGEX.replace(clean, "").trim()
            if (next.isEmpty() || next == clean) return@repeat
            clean = next
        }
        clean = TRAIL_NOISE_REGEX.replace(clean, "")
        clean = clean.replace(Regex("\\s+"), " ").trim(' ', '\t', '\n', '\r', '|', '-', '–', '—', ':', ',', '·', '•')
        return clean.ifEmpty { raw }
    }

    private fun isNoiseSegment(seg: String): Boolean {
        val norm = seg.trim().lowercase(Locale.ROOT)
            .replace(Regex("""[\[\](){}\-–—_|:\/,.?!+&]+"""), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return norm.length < 2 || NOISE_SEG_REGEX.matches(norm)
    }

    fun formatEpisodeLabel(video: VideoItem, index: Int, totalCount: Int): String {
        val title = video.title.trim()
        val explicit = video.episodeLabel.trim()
        if (explicit.isNotEmpty()) {
            val clean = explicit
                .replace(Regex("""\s*\(\s*FB\s*\)\s*$""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s*-\s*END\s*$""", RegexOption.IGNORE_CASE), " (END)")
                .trim()
            if (clean.isNotEmpty()) {
                return if (clean.equals("full", ignoreCase = true)) {
                    if (totalCount > 1 && !Regex("""\bfull\b|trọn\s*bộ""", RegexOption.IGNORE_CASE).containsMatchIn(title)) {
                        "Tập ${index + 1}"
                    } else {
                        "Bản Full"
                    }
                } else {
                    clean
                }
            }
        }

        if (Regex("""tiền\s*truyện""", RegexOption.IGNORE_CASE).containsMatchIn(title)) return "Tiền Truyện"
        if (Regex("""ngoại\s*truyện|phiên\s*ngoại""", RegexOption.IGNORE_CASE).containsMatchIn(title)) {
            Regex("""(?:ngoại\s*truyện|phiên\s*ngoại)\s*[-–—:|(\[]*\s*(?:phần|tập|part|p\.?)\s*(\d+)""", RegexOption.IGNORE_CASE)
                .find(title)?.let { return "Ngoại Truyện P${it.groupValues[1]}" }
            return if (Regex("""phiên\s*ngoại""", RegexOption.IGNORE_CASE).containsMatchIn(title)) "Phiên Ngoại" else "Ngoại Truyện"
        }
        if (Regex("""mùa\s*cuối""", RegexOption.IGNORE_CASE).containsMatchIn(title)) return "Mùa Cuối (END)"
        if (Regex("""phần\s*cuối""", RegexOption.IGNORE_CASE).containsMatchIn(title)) return "Phần Cuối (END)"
        if (Regex("""tập\s*cuối""", RegexOption.IGNORE_CASE).containsMatchIn(title)) return "Tập Cuối (END)"

        Regex("""(?:mùa|season|ss)\s*(\d+)\s*[-–—|:]\s*(?:phần|tập|episode|ep|part|p\.?)\s*(\d+)""", RegexOption.IGNORE_CASE)
            .find(title)?.let { return "Mùa ${it.groupValues[1]} - P${it.groupValues[2]}" }

        Regex("""(?:full\s*)?(?:phần|mùa|season|ss|tập|episode|ep|part|\bp\.?|\bs)\s*(\d+)(?:\s*(?:[-–—+&]|phần|mùa|tập|part|p\.?|s)\s*(?:phần|mùa|tập|part|p\.?|s)?\s*(\d+|end|cuối))+""", RegexOption.IGNORE_CASE)
            .find(title)?.let { m ->
                val kind = when {
                    Regex("mùa", RegexOption.IGNORE_CASE).containsMatchIn(m.value) -> "Mùa"
                    Regex("tập|episode|ep", RegexOption.IGNORE_CASE).containsMatchIn(m.value) -> "Tập"
                    else -> "Phần"
                }
                val endPart = m.groupValues[2].lowercase(Locale.ROOT)
                return if (endPart == "end" || endPart == "cuối") "$kind ${m.groupValues[1]} (END)"
                else "$kind ${m.groupValues[1]}-${m.groupValues[2]}"
            }

        Regex("""(?:full\s*)?(?:phần|mùa|season|ss|(?:^|[\s|\-–—(\[/·•])p\.?|(?:^|[\s|\-–—(\[/·•])s)\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
            .find(title)?.let { m ->
                val kind = if (Regex("mùa", RegexOption.IGNORE_CASE).containsMatchIn(m.value)) "Mùa" else "Phần"
                return "$kind ${m.groupValues[1]}"
            }

        Regex("""(?:tập|episode|ep|part|chương|vol)\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
            .find(title)?.let { return "Tập ${it.groupValues[1]}" }

        if (totalCount == 1 && Regex("""\bfull\b|trọn\s*bộ""", RegexOption.IGNORE_CASE).containsMatchIn(title)) {
            return "Bản Full"
        }
        return "Tập ${index + 1}"
    }

    fun episodeSortKey(video: VideoItem): Int {
        val hay = if (video.episodeLabel.isNotBlank()) "${video.episodeLabel} ${video.title}" else video.title
        if (Regex("""tiền\s*truyện""", RegexOption.IGNORE_CASE).containsMatchIn(hay)) return 0
        if (Regex("""ngoại\s*truyện|phiên\s*ngoại""", RegexOption.IGNORE_CASE).containsMatchIn(hay)) {
            val n = Regex("""(?:phần|tập|part|p\.?)\s*(\d+)""", RegexOption.IGNORE_CASE).find(hay)?.groupValues?.get(1)?.toIntOrNull()
            return if (n != null) 10000 + n else 10000
        }
        Regex("""(?:phần|mùa|season|ss|tập|episode|ep|part|\bp\.?|\bs)\s*(\d+)""", RegexOption.IGNORE_CASE)
            .find(hay)?.groupValues?.get(1)?.toIntOrNull()?.let { n ->
                if (n in 1..9999) return n
            }
        if (Regex("""(?:phần|tập|mùa)\s*cuối|\bend\b""", RegexOption.IGNORE_CASE).containsMatchIn(hay)) return 9999
        return 1
    }

    fun cleanDescription(raw: String): String {
        var clean = raw.replace(Regex("<[^>]*>"), " ").trim()
        if (clean.isEmpty()) return ""
        clean = clean.replace(Regex("""cập\s+nhật\s+từ\s+facebook\b[^:\n]*:\s*""", RegexOption.IGNORE_CASE), "")
        clean = clean.replace(Regex("""\(\s*groups/[^)]+\)""", RegexOption.IGNORE_CASE), "")
        clean = clean.replace(Regex("""https?://\S+""", RegexOption.IGNORE_CASE), "")
        clean = clean.replace(Regex("""(?:^|\s)#[\p{L}\p{N}_]{2,}"""), " ")
        clean = clean.replace(Regex("""(?:đừng\s+quên|nhớ\s+bấm|hãy\s+bấm|tham\s+gia\s+hội\s+viên|liên\s+hệ\s+(?:quảng\s+cáo|bản\s+quyền|hợp\s+tác))[^\n.!?]*[.!?]?""", RegexOption.IGNORE_CASE), " ")
        return clean.replace(Regex("\\s{2,}"), " ").trim(' ', '\t', '\n', '\r', '|', '-', '–', '—', ':', ',')
    }

    fun parseVideoObject(obj: JSONObject): VideoItem? {
        val id = obj.optString("id").trim()
        val title = obj.optString("title").trim()
        if (id.isEmpty() || title.isEmpty()) return null
        val customLinks = obj.optJSONObject("customLinks")
        return VideoItem(
            id = id,
            title = title,
            channelName = obj.optString("channelName").trim().ifEmpty { "PHIM AI" },
            channelId = obj.optString("channelId").trim(),
            timestamp = obj.optLong("timestamp", 0L),
            description = obj.optString("description").trim(),
            thumbnail = obj.optString("thumbnail").trim(),
            seriesGroup = obj.optString("seriesGroup").trim(),
            episodeLabel = obj.optString("episodeLabel").trim(),
            fbLink = customLinks?.optString("fb").orEmpty().trim(),
            ytLink = customLinks?.optString("yt").orEmpty().trim(),
        )
    }

    fun resolveFacebookUrl(video: VideoItem): String? {
        if (video.fbLink.startsWith("http", ignoreCase = true)) return video.fbLink
        FB_CUSTOM_ID_REGEX.find(video.id)?.let {
            return "https://www.facebook.com/watch/?v=${it.groupValues[1]}"
        }
        return null
    }

    fun resolveYoutubeId(video: VideoItem): String? {
        if (YT_ID_REGEX.matches(video.id)) return video.id
        if (video.ytLink.isNotEmpty()) {
            if (YT_ID_REGEX.matches(video.ytLink)) return video.ytLink
            YT_URL_ID_REGEX.find(video.ytLink)?.let { return it.groupValues[1] }
        }
        return null
    }

    fun resolveThumbnailUrl(video: VideoItem, origin: String, coverOverride: String = ""): String {
        val originClean = origin.trim().trimEnd('/')
        fun normalize(raw: String): String? {
            val s = raw.trim()
            if (s.isEmpty()) return null
            return when {
                s.startsWith("//") -> "https:$s"
                s.startsWith("/") -> "$originClean$s"
                s.startsWith("http", ignoreCase = true) -> s
                else -> null
            }
        }
        normalize(coverOverride)?.let { return it }
        normalize(video.thumbnail)?.let { return it }
        resolveYoutubeId(video)?.let { return "https://i.ytimg.com/vi/$it/hqdefault.jpg" }
        resolveFacebookUrl(video)?.let { fb ->
            FB_VIDEO_ID_REGEX.find(fb)?.let {
                return "$originClean/api/fb/thumbnail?videoId=${it.groupValues[1]}"
            }
        }
        return ""
    }

    fun buildSeriesIndex(
        baseVideos: List<VideoItem>,
        overlayVideos: List<VideoItem>,
        seriesOverrides: Map<String, SeriesOverride> = emptyMap(),
        fullSeriesSlugs: Set<String> = emptySet(),
        origin: String = DEFAULT_ORIGIN,
    ): List<SeriesEntry> {
        val byId = LinkedHashMap<String, VideoItem>(baseVideos.size + overlayVideos.size)
        for (v in baseVideos) {
            byId[v.id] = v
        }
        for (v in overlayVideos) {
            val prev = byId[v.id]
            if (prev == null) {
                byId[v.id] = v
            } else {
                byId[v.id] = VideoItem(
                    id = v.id,
                    title = v.title.ifEmpty { prev.title },
                    channelName = v.channelName.ifEmpty { prev.channelName },
                    channelId = v.channelId.ifEmpty { prev.channelId },
                    timestamp = if (v.timestamp > 0L) v.timestamp else prev.timestamp,
                    description = v.description.ifEmpty { prev.description },
                    thumbnail = v.thumbnail.ifEmpty { prev.thumbnail },
                    seriesGroup = v.seriesGroup.ifEmpty { prev.seriesGroup },
                    episodeLabel = v.episodeLabel.ifEmpty { prev.episodeLabel },
                    fbLink = v.fbLink.ifEmpty { prev.fbLink },
                    ytLink = v.ytLink.ifEmpty { prev.ytLink },
                )
            }
        }

        val groups = LinkedHashMap<String, Pair<String, MutableList<VideoItem>>>()
        for (v in byId.values) {
            val baseName = extractBaseName(v.seriesGroup, v.title)
            val slug = slugFromBaseName(baseName, v.id)
            val existing = groups[slug]
            if (existing == null) {
                groups[slug] = baseName to mutableListOf(v)
            } else {
                val chosenName = if (baseName.length in 6 until existing.first.length) baseName else existing.first
                existing.second.add(v)
                if (chosenName != existing.first) groups[slug] = chosenName to existing.second
            }
        }

        val seriesList = ArrayList<SeriesEntry>(groups.size)
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))

        for ((slug, pair) in groups) {
            val baseName = pair.first
            val videos = pair.second.sortedWith(compareBy<VideoItem>({ episodeSortKey(it) }, { it.timestamp }))
            val epCount = videos.size
            var lastUpdated = 0L
            var repVideo = videos.first()
            var bestDesc = ""
            val epTitles = ArrayList<String>(epCount)
            var hasFullCue = false
            val fbEpisodes = mutableListOf<EpisodeEntry>()
            val ytGroups = LinkedHashMap<String, MutableList<EpisodeEntry>>()

            videos.forEachIndexed { idx, v ->
                if (v.timestamp >= lastUpdated) {
                    lastUpdated = v.timestamp
                    repVideo = v
                }
                epTitles.add(v.title)
                if (bestDesc.isEmpty()) {
                    val cleaned = cleanDescription(v.description)
                    if (cleaned.isNotEmpty()) bestDesc = cleaned
                }
                val epLabel = formatEpisodeLabel(v, idx, epCount)
                if (FULL_CUE_REGEX.containsMatchIn("${v.title} $epLabel")) {
                    hasFullCue = true
                }
                val epNumRaw = episodeSortKey(v)
                val epNum = if (epNumRaw in 1..9998) epNumRaw else idx + 1
                val chan = v.channelName.ifEmpty { "PHIM AI" }

                resolveFacebookUrl(v)?.let { fbUrl ->
                    fbEpisodes.add(
                        EpisodeEntry(
                            id = v.id,
                            label = epLabel,
                            number = epNum,
                            fbUrl = fbUrl,
                            ytId = null,
                            channelName = chan,
                            timestamp = v.timestamp,
                        ),
                    )
                }
                resolveYoutubeId(v)?.let { ytId ->
                    ytGroups.getOrPut(chan) { mutableListOf() }.add(
                        EpisodeEntry(
                            id = v.id,
                            label = epLabel,
                            number = epNum,
                            fbUrl = null,
                            ytId = ytId,
                            channelName = chan,
                            timestamp = v.timestamp,
                        ),
                    )
                }
            }

            if (fbEpisodes.isEmpty() && ytGroups.isEmpty()) continue

            val ov = seriesOverrides[slug]
            val isFull = (ov?.isFull == true) || (slug in fullSeriesSlugs) || hasFullCue

            var poster = resolveThumbnailUrl(repVideo, origin, ov?.coverUrl.orEmpty())
            if (poster.isEmpty()) {
                poster = videos.firstNotNullOfOrNull { resolveThumbnailUrl(it, origin).takeIf(String::isNotEmpty) }.orEmpty()
            }

            val primaryChannel = repVideo.channelName.ifEmpty { "PHIM AI" }
            val genres = classifyGenres(baseName, bestDesc, epTitles, primaryChannel, isFull)
            val displayLabels = topDisplayGenreLabels(genres, 2)
            val latestEpLabel = formatEpisodeLabel(videos.last(), epCount - 1, epCount)
            val badge = if (isFull) {
                if (epCount > 1) "FULL ($epCount phần) • T.Minh" else "FULL • T.Minh"
            } else {
                "$latestEpLabel • T.Minh"
            }
            val year = if (lastUpdated > 0L) {
                cal.timeInMillis = lastUpdated
                cal.get(Calendar.YEAR).takeIf { it in 2018..2030 }
            } else {
                null
            }
            val (baseViews, baseRating) = computeBaseStats(baseName, epCount)

            seriesList.add(
                SeriesEntry(
                    slug = slug,
                    title = baseName,
                    channelName = primaryChannel,
                    description = bestDesc,
                    posterUrl = poster,
                    isFull = isFull,
                    lastUpdated = lastUpdated,
                    year = year,
                    episodeCount = epCount,
                    latestEpisodeLabel = latestEpLabel,
                    episodeBadge = badge,
                    genres = genres,
                    displayGenreLabels = displayLabels,
                    fbEpisodes = fbEpisodes,
                    ytGroups = ytGroups,
                    baseViews = baseViews,
                    rating = baseRating,
                ),
            )
        }

        return seriesList.sortedByDescending { it.lastUpdated }
    }

    fun matchesQuery(entry: SeriesEntry, foldedNeedle: String): Boolean {
        if (foldedNeedle.isEmpty()) return true
        val tokens = foldedNeedle.split(' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return true
        val hay = foldText("${entry.title} ${entry.channelName} ${entry.description}")
        return tokens.all { it in hay }
    }

    /** Deterministic base stats matching `daoanhtong.com` (`ti`) and `PhimAICatalogParser.php`. */
    fun computeBaseStats(baseName: String, epCount: Int): Pair<Long, Double> {
        var n = 0
        for (ch in baseName) {
            n = (n shl 5) - n + ch.code
        }
        val r = kotlin.math.abs(n.toLong())
        val safeEp = epCount.coerceAtLeast(1)
        val views = safeEp.toLong() * 260_000L + 280_000L + (r % 950_000L)
        val ratings = doubleArrayOf(9.5, 9.6, 9.7, 9.8, 9.9, 9.4)
        val rating = if (safeEp >= 3) {
            minOf(9.9, Math.round((9.7 + (r % 3L) * 0.1) * 10.0) / 10.0)
        } else {
            ratings[(r % 6L).toInt()]
        }
        return views to rating
    }

    /** Unsigned 32-bit FNV-1a hash matching `daoanhtong.com` (`G`) and `PhimAICatalogParser.php`. */
    fun fnv1a32(str: String): Long {
        var t = 2_166_136_261L
        for (ch in str) {
            t = (t xor ch.code.toLong()) and 0xFFFF_FFFFL
            t = (t * 16_777_619L) and 0xFFFF_FFFFL
        }
        return t
    }

    fun normalizePeriod(period: String?): String {
        val clean = period.orEmpty().trim().lowercase(Locale.ROOT)
        return if (clean in BXH_PERIODS) clean else "week"
    }

    fun periodMeta(period: String = "week", nowMs: Long = System.currentTimeMillis()): PeriodMeta {
        val norm = normalizePeriod(period)
        val tz = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
        val cal = Calendar.getInstance(tz).apply {
            firstDayOfWeek = Calendar.MONDAY
            minimalDaysInFirstWeek = 4
            timeInMillis = nowMs
        }
        val dowFromMon = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7 // 0=Mon..6=Sun
        val mon = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, -dowFromMon) }
        val sun = (mon.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, 6) }
        val weekNum = cal.get(Calendar.WEEK_OF_YEAR)
        val isoYearCal = (mon.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, 3) }
        val isoYear = isoYearCal.get(Calendar.YEAR)
        val monthNum = cal.get(Calendar.MONTH) + 1
        val yearNum = cal.get(Calendar.YEAR)

        val weekKey = String.format(Locale.ROOT, "%04d-W%02d", isoYear, weekNum)
        val monLabel = String.format(Locale.ROOT, "%02d/%02d", mon.get(Calendar.DAY_OF_MONTH), mon.get(Calendar.MONTH) + 1)
        val sunLabel = String.format(Locale.ROOT, "%02d/%02d", sun.get(Calendar.DAY_OF_MONTH), sun.get(Calendar.MONTH) + 1)
        val weekLabel = String.format(Locale.ROOT, "Tuần %02d (%s – %s)", weekNum, monLabel, sunLabel)
        val monthKey = String.format(Locale.ROOT, "%04d-%02d", yearNum, monthNum)
        val monthLabel = String.format(Locale.ROOT, "Tháng %02d/%04d", monthNum, yearNum)
        val yearKey = yearNum.toString()
        val yearLabel = "Năm $yearNum"

        return PeriodMeta(
            period = norm,
            tabLabel = when (norm) {
                "month" -> "Theo Tháng"
                "year" -> "Theo Năm"
                else -> "Theo Tuần"
            },
            key = when (norm) {
                "month" -> monthKey
                "year" -> yearKey
                else -> weekKey
            },
            label = when (norm) {
                "month" -> monthLabel
                "year" -> yearLabel
                else -> weekLabel
            },
            weekKey = weekKey,
            monthKey = monthKey,
            yearKey = yearKey,
        )
    }

    fun formatCompactViews(views: Long): String = when {
        views >= 1_000_000L -> {
            val formatted = String.format(Locale.ROOT, "%.1f", views / 1_000_000.0)
                .trimEnd('0')
                .trimEnd('.')
            "${formatted}M"
        }
        views >= 1_000L -> "${views / 1_000L}K"
        else -> views.coerceAtLeast(0L).toString()
    }

    /** Ranks series entries by `daoanhtong.com` `Bt` deterministic period views & trend. */
    fun rankSeriesByPeriod(
        seriesIndex: List<SeriesEntry>,
        period: String = "week",
        nowMs: Long = System.currentTimeMillis(),
    ): List<RankedSeries> {
        val normPeriod = normalizePeriod(period)
        val meta = periodMeta(normPeriod, nowMs)

        val rows = seriesIndex.map { entry ->
            val epCount = entry.episodeCount.coerceAtLeast(1)
            val baseViews = if (entry.baseViews > 0L) entry.baseViews else computeBaseStats(entry.title, epCount).first
            val seed = "${entry.channelName}::${entry.title}"
            val c = fnv1a32("$seed::${meta.weekKey}")
            val l = fnv1a32("$seed::${meta.monthKey}")
            val u = fnv1a32("$seed::${meta.yearKey}")

            val ageDays = if (entry.lastUpdated > 0L) {
                ((nowMs - entry.lastUpdated) / 86_400_000.0).coerceAtLeast(0.0)
            } else {
                15.0
            }
            val f = baseViews.coerceAtLeast(120_000L).toDouble()
            val p = minOf(epCount, 12) * 0.06
            val m = if (entry.isFull) 0.14 else 0.0

            val weekRecency = when {
                ageDays <= 7.0 -> 1.85
                ageDays <= 14.0 -> 1.45
                ageDays <= 30.0 -> 1.05
                ageDays <= 90.0 -> 0.65
                else -> 0.42
            }
            val weekJitter = 0.68 + ((c % 1000L) / 1000.0) * 0.72
            val weekViews = kotlin.math.round((f * 0.11 + epCount * 14_500.0) * weekRecency * weekJitter * (1.0 + m * 0.5)).toLong()

            val monthRecency = when {
                ageDays <= 30.0 -> 1.55
                ageDays <= 60.0 -> 1.20
                ageDays <= 120.0 -> 0.88
                else -> 0.62
            }
            val monthJitter = 0.72 + ((l % 1000L) / 1000.0) * 0.62
            val monthViews = maxOf(
                kotlin.math.round(weekViews * 2.15).toLong(),
                kotlin.math.round((f * 0.36 + epCount * 42_000.0) * monthRecency * monthJitter * (1.0 + m * 0.8)).toLong(),
            )

            val yearJitter = 0.86 + ((u % 1000L) / 1000.0) * 0.48
            val yearViews = maxOf(
                kotlin.math.round(monthViews * 2.4).toLong(),
                kotlin.math.round(f * (1.25 + p + m) * yearJitter).toLong(),
            )

            val periodViews = when (normPeriod) {
                "month" -> monthViews
                "year" -> yearViews
                else -> weekViews
            }

            val (trend, steps) = when {
                normPeriod == "week" && ageDays <= 7.0 -> "new" to 0
                normPeriod == "month" && ageDays <= 14.0 -> "new" to 0
                else -> {
                    val h = ((when (normPeriod) {
                        "month" -> l
                        "year" -> u
                        else -> c
                    }) % 7L).toInt()
                    when {
                        h <= 2 -> "up" to ((h % 3) + 1)
                        h == 3 -> "down" to 1
                        else -> "steady" to 0
                    }
                }
            }

            RankedSeries(
                rank = 0,
                entry = entry,
                periodViews = periodViews,
                viewsFormatted = formatCompactViews(periodViews),
                trend = trend,
                trendSteps = steps,
            )
        }

        val sorted = rows.sortedWith(
            compareByDescending<RankedSeries> { it.periodViews }
                .thenByDescending { it.entry.rating }
                .thenByDescending { it.entry.lastUpdated },
        )
        return sorted.mapIndexed { idx, row -> row.copy(rank = idx + 1) }
    }

    private val RELATED_BRACKET_TAIL_REGEX = Regex(
        """\s*[\(\[]\s*(?:phần|phan|mùa|mua|season|ss|part|ova|oad|movie|ngoại\s*truyện|phiên\s*ngoại|tiền\s*truyện|hậu\s*truyện|đặc\s*biệt|niên\s*phiên|bản\s*đặc\s*biệt|full|thuyết\s*minh|lồng\s*tiếng|vietsub|4k|hd|rmk|end|\d{4})[^)\]]*[\)\]]\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val RELATED_COLON_SUBTITLE_REGEX = Regex(
        """\s*:\s*(?:phần|phan|mùa|mua|season|ss|part|ova|oad|movie|the\s*movie|ngoại\s*truyện|phiên\s*ngoại|tiền\s*truyện|hậu\s*truyện|đặc\s*biệt|niên\s*phiên)\b.*$""",
        RegexOption.IGNORE_CASE,
    )
    private val RELATED_PART_TAIL_REGEX = Regex(
        """\s*(?:[-–—|:·•]\s*)?\b(?:phần|phan|mùa|mua|season|ss|part|vol|book)\s*(?:\d+(?:\s*[-–—+&]\s*\d+)?|i{1,3}|iv|vi{0,3}|cuối|end|đặc\s*biệt)\s*(?:[-–—:]\s*.*)?$""",
        RegexOption.IGNORE_CASE,
    )
    private val RELATED_SPECIAL_TAIL_REGEX = Regex(
        """\s*(?:[-–—|:·•]\s*)?\b(?:ova|oad|the\s*movie|movie|ngoại\s*truyện|phiên\s*ngoại|tiền\s*truyện|hậu\s*truyện|đặc\s*biệt|niên\s*phiên|phần\s*tổng\s*kết)\b(?:\s*\d+)?(?:\s*[-–—:]\s*.*)?$""",
        RegexOption.IGNORE_CASE,
    )
    private val RELATED_TRAILING_NUMBER_REGEX = Regex("""\s+(?:[2-9]|1[0-2]|II|III|IV|V|VI|VII|VIII)$""")
    private val RELATED_PART_NUMBER_REGEX = Regex("""\b(?:phần|phan|mùa|mua|season|ss|part)\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val RELATED_ROMAN_TAIL_REGEX = Regex("""(?:^|\s)(II|III|IV|V|VI|VII|VIII)\s*$""")
    private val RELATED_STANDALONE_NUM_TAIL_REGEX = Regex("""(?:^|\s)([2-9]|1[0-2])\s*$""")

    internal fun extractFranchiseRootFolded(title: String): String {
        var clean = title.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return ""
        clean = RELATED_BRACKET_TAIL_REGEX.replace(clean, "")
        clean = RELATED_COLON_SUBTITLE_REGEX.replace(clean, "")
        for (i in 0 until 2) {
            val next = RELATED_PART_TAIL_REGEX.replace(clean, "").trim()
            if (next.isNotEmpty() && next != clean) {
                clean = next
                continue
            }
            val next2 = RELATED_SPECIAL_TAIL_REGEX.replace(clean, "").trim()
            if (next2.isNotEmpty() && next2 != clean) {
                clean = next2
                continue
            }
            break
        }
        val words = clean.split(' ').filter { it.isNotEmpty() }
        if (words.size >= 3) {
            val stripped = RELATED_TRAILING_NUMBER_REGEX.replace(clean, "").trim()
            if (stripped.length >= 5) {
                clean = stripped
            }
        }
        clean = clean.trim(' ', '\t', '\n', '\r', '|', '-', '–', '—', ':', ',', '·', '•')
        return foldText(clean)
    }

    private fun extractPartSortOrder(title: String): Int {
        val lower = title.lowercase(Locale.ROOT)
        if ("tiền truyện" in lower || "tien truyen" in lower) return 0
        RELATED_PART_NUMBER_REGEX.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            return it * 10
        }
        if ("phần cuối" in lower || "mùa cuối" in lower) return 490
        if (Regex("""\bova\b""").containsMatchIn(lower)) return 500
        if (Regex("""\bmovie\b""").containsMatchIn(lower)) return 600
        if ("ngoại truyện" in lower || "ngoai truyen" in lower || "phiên ngoại" in lower || "phien ngoai" in lower) return 700
        if ("đặc biệt" in lower || "niên phiên" in lower) return 800
        RELATED_STANDALONE_NUM_TAIL_REGEX.find(title.trim())?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            return it * 10
        }
        RELATED_ROMAN_TAIL_REGEX.find(title.trim())?.groupValues?.getOrNull(1)?.let { roman ->
            val map = mapOf("II" to 2, "III" to 3, "IV" to 4, "V" to 5, "VI" to 6, "VII" to 7, "VIII" to 8)
            map[roman]?.let { return it * 10 }
        }
        return 10
    }

    fun findRelatedSeries(
        target: SeriesEntry,
        index: List<SeriesEntry>,
        limit: Int = 12,
    ): List<SeriesEntry> {
        if (limit <= 0 || index.isEmpty()) return emptyList()
        val rootFolded = extractFranchiseRootFolded(target.title)
        if (rootFolded.length < 4) return emptyList()
        val rootWords = rootFolded.split(' ').count { it.isNotEmpty() }
        val allowPrefixMatch = rootWords >= 2 && rootFolded.length >= 8

        return index
            .asSequence()
            .filter { cand -> cand.slug != target.slug }
            .filter { cand ->
                val candRoot = extractFranchiseRootFolded(cand.title)
                candRoot == rootFolded || (allowPrefixMatch && candRoot.startsWith("$rootFolded "))
            }
            .sortedWith(
                compareBy<SeriesEntry> { extractPartSortOrder(it.title) }
                    .thenBy { it.title.lowercase(Locale.ROOT) },
            )
            .take(limit)
            .toList()
    }
}
