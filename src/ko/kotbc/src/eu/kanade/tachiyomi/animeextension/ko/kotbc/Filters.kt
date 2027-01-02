package eu.kanade.tachiyomi.animeextension.ko.kotbc

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import java.util.Calendar

internal open class ChoiceFilter(name: String, private val choices: List<Pair<String, String>>) : AnimeFilter.Select<String>(name, (listOf("<선택 안 함>") + choices.map { it.first }).toTypedArray()) {
    val selected: String get() = choices.getOrNull(state - 1)?.second.orEmpty()
}

internal class GenreFilter : ChoiceFilter("장르", genres.map { it to it })

internal class YearFilter :
    ChoiceFilter(
        "연도",
        (Calendar.getInstance().get(Calendar.YEAR) downTo 2010).map { "$it" to "$it" } +
            listOf(
                "2005-2009" to "2005-2009",
                "2000-2004" to "2000-2004",
                "1990-1999" to "1990-1999",
                "1980-1989" to "1980-1989",
                "1979 이전" to "0-1979",
            ),
    )

// The site's own names in its own order
private val genres = listOf(
    "액션",
    "스릴러",
    "범죄",
    "공포",
    "미스터리",
    "재난",
    "서스펜스",
    "드라마",
    "코미디",
    "로맨스",
    "멜로",
    "가족",
    "휴먼",
    "힐링",
    "복수",
    "틴에이저",
    "연애",
    "성장",
    "일상",
    "청춘",
    "로맨틱 코미디",
    "판타지",
    "SF",
    "어드벤처",
    "전쟁",
    "시대극",
    "무협",
    "서사",
    "역사",
    "사극",
    "서부",
    "음악",
    "스포츠",
    "음식",
    "법정",
    "오피스",
    "의학",
    "요리",
    "애니메이션",
    "다큐멘터리",
    "뮤지컬",
    "전기",
    "시트콤",
    "단편",
    "공연",
    "예능",
    "시사",
    "리얼리티",
    "버라이어티",
    "교양",
    "토크",
    "여행",
    "서바이벌",
    "시상식",
)
