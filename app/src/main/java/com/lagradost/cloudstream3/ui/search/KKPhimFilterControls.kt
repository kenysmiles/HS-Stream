package com.lagradost.cloudstream3.ui.search

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.lagradost.cloudstream3.hs.providers.KKPhimSearchFilter
import java.util.Calendar

internal fun resolveProviderIndexWithHeaders(
    listPosition: Int,
    headerCount: Int,
    itemCount: Int,
): Int? {
    val index = listPosition - headerCount
    return index.takeIf { it in 0 until itemCount }
}

internal class KKPhimFilterControls(
    context: Context,
    initial: KKPhimSearchFilter,
) {
    private data class Option(val label: String, val value: String) {
        override fun toString(): String = label
    }

    val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(16.dp, 8.dp, 16.dp, 12.dp)
    }
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }

    private val category = spinner("Thể loại", categories, initial.category)
    private val country = spinner("Quốc gia", countries, initial.country)
    private val year = spinner(
        "Năm phát hành",
        listOf(Option("Tất cả", "")) +
            (Calendar.getInstance().get(Calendar.YEAR) downTo 1970).map { Option(it.toString(), it.toString()) },
        initial.year
    )
    private val language = spinner(
        "Ngôn ngữ",
        listOf(
            Option("Tất cả", ""),
            Option("Vietsub", "vietsub"),
            Option("Thuyết minh", "thuyet-minh"),
            Option("Lồng tiếng", "long-tieng"),
        ),
        initial.sortLang
    )
    private val sortField = spinner(
        "Sắp xếp theo",
        listOf(
            Option("Mới cập nhật", "modified.time"),
            Option("Năm phát hành", "year"),
            Option("ID", "_id"),
        ),
        initial.sortField
    )
    private val sortType = spinner(
        "Thứ tự",
        listOf(Option("Giảm dần", "desc"), Option("Tăng dần", "asc")),
        initial.sortType
    )

    init {
        val toggle = MaterialButton(context).apply {
            text = "Bộ lọc nâng cao (Thể loại / Quốc gia / Ngôn ngữ) ▾"
            isAllCaps = false
            setOnClickListener {
                val opening = content.visibility != View.VISIBLE
                content.visibility = if (opening) View.VISIBLE else View.GONE
                text = if (opening) "Bộ lọc nâng cao (Thể loại / Quốc gia / Ngôn ngữ) ▴" else "Bộ lọc nâng cao (Thể loại / Quốc gia / Ngôn ngữ) ▾"
            }
        }
        val reset = MaterialButton(context).apply {
            text = "Đặt lại bộ lọc"
            isAllCaps = false
            setOnClickListener {
                category.setSelection(0)
                country.setSelection(0)
                year.setSelection(0)
                language.setSelection(0)
                sortField.setSelection(0)
                sortType.setSelection(0)
            }
        }
        content.addView(reset)
        root.addView(toggle)
        root.addView(content)
    }

    fun value(): KKPhimSearchFilter = KKPhimSearchFilter(
        category = category.optionValue(),
        country = country.optionValue(),
        year = year.optionValue(),
        sortField = sortField.optionValue(),
        sortType = sortType.optionValue(),
        sortLang = language.optionValue(),
    )

    private fun spinner(label: String, options: List<Option>, selected: String): Spinner {
        content.addView(TextView(root.context).apply {
            text = label
            setTypeface(typeface, Typeface.BOLD)
            setPadding(4.dp, 10.dp, 4.dp, 2.dp)
        })
        return Spinner(root.context).apply {
            adapter = ArrayAdapter(
                root.context,
                android.R.layout.simple_spinner_dropdown_item,
                options
            )
            setSelection(options.indexOfFirst { it.value == selected }.coerceAtLeast(0))
            isFocusable = true
            content.addView(this)
        }
    }

    private fun Spinner.optionValue(): String = (selectedItem as? Option)?.value.orEmpty()

    private val Int.dp: Int
        get() = (this * root.resources.displayMetrics.density).toInt()

    private companion object {
        val categories = listOf(
            Option("Tất cả", ""), Option("Bí ẩn", "bi-an"), Option("Chiến tranh", "chien-tranh"),
            Option("Chính kịch", "chinh-kich"), Option("Cổ trang", "co-trang"),
            Option("Gia đình", "gia-dinh"), Option("Hài hước", "hai-huoc"),
            Option("Hành động", "hanh-dong"), Option("Hình sự", "hinh-su"),
            Option("Học đường", "hoc-duong"), Option("Khoa học", "khoa-hoc"),
            Option("Kinh dị", "kinh-di"), Option("Kinh điển", "kinh-dien"),
            Option("Lịch sử", "lich-su"), Option("Miền Tây", "mien-tay"),
            Option("Phim 18+", "phim-18"), Option("Phim ngắn", "phim-ngan"),
            Option("Phiêu lưu", "phieu-luu"), Option("Thần thoại", "than-thoai"),
            Option("Thể thao", "the-thao"), Option("Trẻ em", "tre-em"),
            Option("Tài liệu", "tai-lieu"), Option("Tâm lý", "tam-ly"),
            Option("Tình cảm", "tinh-cam"), Option("Viễn tưởng", "vien-tuong"),
            Option("Võ thuật", "vo-thuat"), Option("Âm nhạc", "am-nhac"),
        )

        val countries = listOf(
            Option("Tất cả", ""), Option("Anh", "anh"), Option("Ba Lan", "ba-lan"),
            Option("Brazil", "brazil"), Option("Bồ Đào Nha", "bo-dao-nha"),
            Option("Canada", "canada"), Option("Châu Phi", "chau-phi"), Option("Hà Lan", "ha-lan"),
            Option("Hàn Quốc", "han-quoc"), Option("Hồng Kông", "hong-kong"),
            Option("Indonesia", "indonesia"), Option("Malaysia", "malaysia"),
            Option("Mexico", "mexico"), Option("Na Uy", "na-uy"), Option("Nam Phi", "nam-phi"),
            Option("Nga", "nga"), Option("Nhật Bản", "nhat-ban"), Option("Philippines", "philippines"),
            Option("Pháp", "phap"), Option("Quốc gia khác", "quoc-gia-khac"),
            Option("Thái Lan", "thai-lan"), Option("Thổ Nhĩ Kỳ", "tho-nhi-ky"),
            Option("Thụy Sĩ", "thuy-si"), Option("Thụy Điển", "thuy-dien"),
            Option("Trung Quốc", "trung-quoc"), Option("Tây Ban Nha", "tay-ban-nha"),
            Option("UAE", "uae"), Option("Ukraina", "ukraina"), Option("Việt Nam", "viet-nam"),
            Option("Âu Mỹ", "au-my"), Option("Úc", "uc"), Option("Ý", "y"),
            Option("Đan Mạch", "dan-mach"), Option("Đài Loan", "dai-loan"),
            Option("Đức", "duc"), Option("Ả Rập Xê Út", "a-rap-xe-ut"), Option("Ấn Độ", "an-do"),
        )
    }
}
