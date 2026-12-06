package com.fallgist.nishinomiyalibrary.data.remote.licsxp

import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.BookDetailParser
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.CalendarParser
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.EmptyBookshelfPage
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.LoanListParser
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.LoginFormParser
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.NewArrivalListParser
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.NewArrivalMenuParser
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.ParseException
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.ReservationListParser
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.SearchResultParser
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.ShelfParser
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.ShelfListParser
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.SummaryParser
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.TifSearchResultParser
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.TifSingleHitParser
import com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.UsrReadListParser
import com.fallgist.nishinomiyalibrary.domain.model.BookDetail
import com.fallgist.nishinomiyalibrary.domain.model.NewArrival
import com.fallgist.nishinomiyalibrary.domain.model.SearchPage
import com.fallgist.nishinomiyalibrary.domain.model.SearchQuery
import com.fallgist.nishinomiyalibrary.domain.model.StockFilter
import com.fallgist.nishinomiyalibrary.domain.model.ReadingRecord
import com.fallgist.nishinomiyalibrary.domain.model.ReadingRecordKey
import com.fallgist.nishinomiyalibrary.domain.model.ReservationState
import java.time.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jsoup.Jsoup
import okhttp3.FormBody

/**
 * [session] はメンバーとしての通信（同期・予約・取消・延長・本棚の変更）に使う根セッション。
 * [browseSession] は閲覧6操作（[search]・[autocomplete]・[isLendable]・[bookDetail]・
 * [closedDays]・[newArrivals]）専用のセッションで、Cookieも順番待ちの仕組みも[session]と
 * 独立させることで、メンバーの一連の通信（[LicsXpSession.withExclusiveRequestSequence]による占有）が
 * 閲覧の通信を遅らせないようにする(docs/design/browse-lane.md)。
 * 既定値[session]は既存呼出し(テスト等)との互換用であり、分離は効かない。
 * 本番のDI([com.fallgist.nishinomiyalibrary.data.repository.di.RepositoryProvisionModule])では
 * 必ず別インスタンスを渡すこと。
 */
class LicsXpClient(
    private val session: LicsXpSession = LicsXpSession(),
    private val browseSession: LicsXpSession = session,
) : LibraryGateway, CurrentCirculationGateway {
    private val json = Json { ignoreUnknownKeys = true }

    /** 既存の具体クライアント呼出しとの互換用。 */
    suspend fun fetchUserData(cardNumber: String, password: String): UserData =
        fetchUserData(cardNumber, password, emptySet())

    /**
     * 詳細検索(`WOpacTifSchCmpd`)の経路で検索する(docs/design/search-sort-filter.md §3.2)。
     * キーワード検索も「キーワードだけの条件」としてここを通る。ページを取るたびに、
     * 検索→(在庫状況)→(並べ替え)→(ページ送り)を1つの閲覧セッションの中で順に行う。
     */
    override suspend fun search(query: SearchQuery, page: Int): SearchPage = mapErrors {
        require(page >= 1) { "page は1以上で指定してください" }
        require(query.validate().isEmpty()) { "検索条件が不正です: ${query.validate()}" }

        // 並べ替え・在庫状況はサーバ側の検索状態で切り替わるため、一連の通信の途中に別の閲覧の通信
        // (自動補完・書誌詳細など)が割り込まないよう、閲覧セッションの排他区間で囲む。
        // その間、他の閲覧操作は待たされる(開始間隔500msの規則は区間内でも守られる)。
        browseSession.withExclusiveRequestSequence {
            val sequence = this
            val searchForm = sequence.get("WOpacTifSchCmpdDispAction.do")
            requireNotMaintenance(searchForm)
            browseSession.updateTokens(searchForm)

            var html = sequence.post(
                path = "WOpacTifSchCmpdExecAction.do",
                query = mapOf("tifschcmpd" to "1"),
                form = TifSearchRequests.executeForm(query),
            )
            requireNotMaintenance(html)
            // 0件は結果の表ではなく入力画面が返る。以降の通信は無意味なのでここで打ち切る。
            if (TifSearchResultParser.isZeroResult(html)) return@withExclusiveRequestSequence emptyPage()
            // 1件だけ該当すると結果の表ではなく書誌詳細の画面が返る。並べ替え・ページ送りは送らない。
            if (TifSingleHitParser.isSingleHitDetail(html)) {
                return@withExclusiveRequestSequence singleHitPage(html, query.stock, page)
            }
            browseSession.updateTokens(html)

            if (query.stock != StockFilter.ALL) {
                html = sequence.post(
                    path = "WOpacWebTifTilListStockStateSearchAction.do",
                    form = TifSearchRequests.stockStateForm(html, query.stock),
                )
                requireNotMaintenance(html)
                if (TifSearchResultParser.isZeroResult(html)) return@withExclusiveRequestSequence emptyPage()
                // サイトの絞り込みの結果が1件のときも書誌詳細が返る。絞り込み済みなのでそのまま返す。
                if (TifSingleHitParser.isSingleHitDetail(html)) {
                    return@withExclusiveRequestSequence singleHitPage(html, StockFilter.ALL, page)
                }
                browseSession.updateTokens(html)
            }

            val sort = query.sort
            if (sort != null) {
                // 状態の判断は見出しの▲▼ではなく hidden の sortKey・isAsc で行う(実行直後は見出しが
                // 「書名▲」でも hidden は空)。同じキーを送るたびに向きが切り替わるので、望む状態に
                // なるまで送る。2回送っても合わなければサイトの仕様変更として失敗にする。
                var attempts = 0
                while (TifSearchResultParser.parseHiddenSort(html)?.matches(sort) != true) {
                    if (attempts == MAX_SORT_ATTEMPTS) {
                        throw LibraryError.Parse("search_sort", "並べ替えを指定の状態にできませんでした")
                    }
                    attempts += 1
                    html = sequence.get(
                        path = "WOpacTifTilListDispAction.do",
                        query = mapOf(
                            "sortKey" to sort.key.siteKey,
                            "startIndex" to "0",
                            "notPageSort" to "1",
                            "hash" to browseSession.requireTokens().hash,
                        ),
                    )
                    requireNotMaintenance(html)
                    browseSession.updateTokens(html)
                }
            }

            if (page >= 2) {
                html = sequence.get(
                    path = "WOpacTifTilListDispAction.do",
                    query = mapOf(
                        "sortKey" to sort?.key?.siteKey.orEmpty(),
                        "startIndex" to ((page - 1) * SEARCH_PAGE_SIZE).toString(),
                        "hash" to browseSession.requireTokens().hash,
                    ),
                )
                requireNotMaintenance(html)
                browseSession.updateTokens(html)
            }

            // 最終応答で、並べ替え(hidden と見出しの▲▼の両方)と在庫状況が指定どおり保たれていることを確かめる。
            val parsed = TifSearchResultParser.parse(html)
            if (sort != null &&
                (TifSearchResultParser.parseHiddenSort(html)?.matches(sort) != true || parsed.currentSort != sort)
            ) {
                throw LibraryError.Parse("search_sort", "並べ替えの状態が指定どおり保たれていません")
            }
            if (query.stock != StockFilter.ALL &&
                TifSearchResultParser.parseStockState(html) != query.stock.siteCode
            ) {
                throw LibraryError.Parse("search_stock", "在庫状況の絞り込みが保たれていません")
            }
            // 次ページの有無は「次へ」リンクか、件数とページ番号のどちらかで真なら「あり」とする
            // (片方の表示が変わっても取りこぼさない。矛盾したときは取りこぼすより多く出す側に倒す)。
            parsed.copy(hasNext = parsed.hasNext || page * SEARCH_PAGE_SIZE < parsed.totalCount)
        }
    }

    private fun emptyPage() = SearchPage(emptyList(), 0, false)

    /**
     * 書誌詳細の画面(1件だけ該当)を1件の検索結果にする。[stock] はアプリ側で判定する
     * (サイトの絞り込みを使えないため)。2ページ目以降は空。currentSort は常に null
     * (並べ替えの対象が無く、表の見出しも無い)。
     */
    private fun singleHitPage(html: String, stock: StockFilter, page: Int): SearchPage {
        requireNotMaintenance(html)
        browseSession.updateTokensIfPresent(html)
        val single = TifSingleHitParser.parse(html)
        val keep = when (stock) {
            StockFilter.ALL -> true
            StockFilter.LENDABLE_ONLY -> single.hit.lendable == true
            // 推定: 帯出区分に「帯出可」以外が1つでもあれば館内閲覧のみの資料を含むとみなす。
            // サイトの「館内閲覧のみ」の厳密な条件は未確認。
            StockFilter.READING_ROOM_ONLY -> single.lendClasses.any { it != "帯出可" }
        }
        val hits = if (keep) listOf(single.hit) else emptyList()
        return SearchPage(
            hits = if (page >= 2) emptyList() else hits,
            totalCount = hits.size,
            hasNext = false,
        )
    }

    /**
     * 旧キーワード検索(かんたん検索 `WOpacEsSchCmpd`)。現在は使っていない。
     * 設計書 §7-1 のとおり、詳細検索の経路とかんたん検索で中身が違って問題になった場合に、
     * キーワード検索だけをこちらへ戻せるよう通信の入口を残してある(戻す手順: [search] から
     * キーワードだけの条件をこれへ委譲する)。
     */
    internal suspend fun searchByEsKeyword(keyword: String, page: Int): SearchPage = mapErrors {
        require(page >= 1) { "page は1以上で指定してください" }

        val searchForm = browseSession.get("WOpacEsSchCmpdDispAction.do")
        requireNotMaintenance(searchForm)
        browseSession.updateTokens(searchForm)

        val firstPageHtml = browseSession.post(
            path = "WOpacEsSchCmpdExecAction.do",
            form = FormBody.Builder()
                .add("condition1Text", keyword)
                .add("gamenid", "tiles.WEsSchCmpd")
                .add("tifKanrabtn", "1")
                .add("loccodschkflg", "nocheck")
                .add("returnid", "")
                .add("hash", "")
                .add("chkflg", "")
                .build(),
        )
        requireNotMaintenance(firstPageHtml)
        browseSession.updateTokens(firstPageHtml)

        val pageHtml = if (page == 1) {
            firstPageHtml
        } else {
            val tokens = browseSession.requireTokens()
            browseSession.post(
                path = "WOpacWebEsTilSubListAction.do",
                query = mapOf(
                    "sortKey" to "",
                    "startIndex" to ((page - 1) * SEARCH_PAGE_SIZE).toString(),
                    "hash" to tokens.hash,
                ),
                form = tokenForm(tokens),
            ).also {
                requireNotMaintenance(it)
                browseSession.updateTokens(it)
            }
        }
        SearchResultParser.parse(pageHtml)
    }

    override suspend fun autocomplete(keyword: String): List<String> = mapErrors {
        val body = browseSession.get(
            path = "WOpacEsApiAutoCompleteAction.do",
            query = mapOf("keyword" to keyword),
        )
        requireNotMaintenance(body)
        parseStringArray(body, "autocomplete")
    }

    override suspend fun isLendable(tilcod: String): Boolean? = mapErrors {
        val body = browseSession.post(
            path = "getIsLend.do",
            form = FormBody.Builder().add("tilcod", tilcod).build(),
        )
        requireNotMaintenance(body)
        val value = parseObject(body, "is_lend")["isLend"] as? JsonPrimitive
        when (value?.content) {
            "1" -> true
            "0" -> false
            else -> null
        }
    }

    override suspend fun bookDetail(tilcod: String): BookDetail = mapErrors {
        val html = browseSession.get(
            path = "WOpacTifTilListToTifTilDetailAction.do",
            query = mapOf("urlNotFlag" to "1", "tilcod" to tilcod),
        )
        requireNotMaintenance(html)
        BookDetailParser.parse(html)
    }

    override suspend fun closedDays(libraryCode: String): List<LocalDate> = mapErrors {
        val html = browseSession.get(
            path = "WOpacMnuTopInitAction.do",
            query = mapOf(
                "WebLinkFlag" to "1",
                "moveToGamenId" to "msgcld",
                "loccod" to libraryCode,
            ),
        )
        requireNotMaintenance(html)
        CalendarParser.parse(html)
    }

    override suspend fun newArrivals(): List<NewArrival> = mapErrors {
        // 認証不要の公開ページ。ジャンル一覧→各ジャンルの順にGETし、tilcodで名寄せする。
        val menuHtml = browseSession.get(
            path = "WOpacMsgNewMenuDispAction.do",
            query = mapOf("moveToGamenId" to "msgnewmenu"),
        )
        requireNotMaintenance(menuHtml)
        val genreCodes = NewArrivalMenuParser.parseGenreCodes(menuHtml)

        // 先勝ちで重複を除く。複数ジャンルに現れる資料は最初に見つけたジャンルの行を採用。
        val byTilcod = LinkedHashMap<String, NewArrival>()
        for (code in genreCodes) {
            val listHtml = browseSession.get(
                path = "WOpacMsgNewMenuToMsgNewListAction.do",
                query = mapOf("newMenuCode" to code),
            )
            requireNotMaintenance(listHtml)
            for (arrival in NewArrivalListParser.parse(listHtml)) {
                byTilcod.putIfAbsent(arrival.tilcod, arrival)
            }
        }
        byTilcod.values.toList()
    }

    override suspend fun fetchUserData(
        cardNumber: String,
        password: String,
        knownReadingRecordKeys: Set<ReadingRecordKey>,
    ): UserData = mapErrors {
        val prefix = openCurrentCirculationPrefix(cardNumber, password)
        val userSession = prefix.session
        val shelfHtml = openUserPage(userSession, "mybooklist")
        // 本棚解析ブロック全体(一覧の解析・現在本棚の解析・他本棚への切り替えと解析)をまとめて捕捉する。
        // 実物のHTMLでは新規作成画面でもShelfListParserが成功してしまい、ShelfParserで初めて
        // ParseExceptionが飛ぶため、ShelfListParserだけを囲んでも同期全体が落ちる。
        // 捕捉するのはParseExceptionだけとし、ネットワーク・メンテナンス・認証の失敗は従来どおり伝播させる
        // (通信障害を「本棚が無い」と誤読しないため)。
        // 別理由の解析不能を0件と誤判定してローカルの本棚を消さないよう、失敗時は本棚取得だけをスキップし、
        // 他データは通常どおり取得する (docs/design/account-and-bookshelf-fixes.md §2.3.A)。
        // ただし、実物の0件画面と共通判定できる場合(EmptyBookshelfPage.matches)に限り、本棚0件として
        // 取得できたことにする(docs/design/bookshelf-create-from-empty.md §6.3)。
        val shelfSync = try {
            val listedShelves = ShelfListParser.parse(shelfHtml)
            val currentShelf = ShelfParser.parse(shelfHtml)
            val listedCurrentShelf = listedShelves.firstOrNull { it.no == currentShelf.shelf.no }
                ?: throw ParseException("shelf", "現在の本棚が一覧にありません")
            if (listedCurrentShelf.name != currentShelf.shelf.name) {
                throw ParseException("shelf", "現在の本棚名が一覧と一致しません")
            }
            val parsedShelves = mutableMapOf(currentShelf.shelf.no to currentShelf)
            for (shelf in listedShelves) {
                if (shelf.no == currentShelf.shelf.no) continue
                val tokens = userSession.requireTokens()
                val otherShelfHtml = userSession.post(
                    path = "WOpacSdiBookListToOtherBookDispAction.do",
                    query = mapOf("flg" to "1"),
                    form = FormBody.Builder()
                        .add("hash", tokens.hash)
                        .add("gamenid", "tiles.WSdiBookList")
                        .add("otherbook", shelf.no.toString())
                        .add("tilcod", "")
                        .add("btnflg", "")
                        .build(),
                )
                requireNotMaintenance(otherShelfHtml)
                userSession.updateTokens(otherShelfHtml)
                val parsedShelf = ShelfParser.parse(otherShelfHtml)
                if (parsedShelf.shelf != shelf) {
                    throw ParseException("shelf", "切替後の本棚が要求した本棚と一致しません")
                }
                parsedShelves[shelf.no] = parsedShelf
            }
            ShelfSyncResult(
                shelves = listedShelves,
                shelfItems = listedShelves.flatMap { shelf -> requireNotNull(parsedShelves[shelf.no]).items },
            )
        } catch (exception: ParseException) {
            if (EmptyBookshelfPage.matches(shelfHtml)) {
                ShelfSyncResult(shelves = emptyList(), shelfItems = emptyList())
            } else {
                null
            }
        }
        val readingRecords = fetchReadingRecords(userSession, knownReadingRecordKeys)

        UserData(
            summary = SummaryParser.parse(prefix.loansHtml),
            loans = prefix.loans,
            reservations = prefix.reservations,
            shelves = shelfSync?.shelves ?: emptyList(),
            shelfItems = shelfSync?.shelfItems ?: emptyList(),
            shelvesAvailable = shelfSync != null,
            readingRecords = readingRecords,
        )
    }

    /**
     * 通常同期の要求列の厳密な接頭辞だけを実行する。ここで止める呼出しは本棚・読書履歴に触れない。
     */
    override suspend fun fetchCurrentCirculation(cardNumber: String, password: String): CurrentCirculationSnapshot = mapErrors {
        val prefix = openCurrentCirculationPrefix(cardNumber, password)
        CurrentCirculationSnapshot(
            loans = prefix.loans,
            reservations = prefix.reservations,
            reservationListComplete = prefix.reservationListComplete,
        )
    }

    private suspend fun openCurrentCirculationPrefix(cardNumber: String, password: String): AuthenticatedUserPrefix {
        // 認証Cookieを公開検索などのセッションと共有しない。
        val userSession = session.newIsolatedSession()
        // 通常ページへのアクセスで、分離セッションのJSESSIONIDを有効化する。
        userSession.get("WOpacEsSchCmpdDispAction.do")
        val loginForm = userSession.get(
            path = "OpacInitLoginAction.do",
            query = mapOf("subSystemFlag" to "0"),
        )
        requireNotMaintenance(loginForm)
        userSession.post(
            path = "j_security_check",
            query = mapOf("subSystemFlag" to "0"),
            form = LoginFormParser.parse(loginForm).buildForm(cardNumber, password),
        )
        val menu = userSession.get(
            path = "WOpacMnuTopInitAction.do",
            query = mapOf("WebLinkFlag" to "1"),
        )
        classifyLoginMenu(menu)
        userSession.updateTokens(menu)
        val loansHtml = openUserPage(userSession, "usrlend")
        val reservationsHtml = openUserPage(userSession, "usrrsv")
        val reservations = ReservationListParser.parse(reservationsHtml)
        // 予約数はメニューではなく、通常同期でUserSummaryにも使う貸出ページのサマリを正本にする。
        val reservationCount = runCatching { SummaryParser.parse(loansHtml).reservationCount }.getOrNull()
        return AuthenticatedUserPrefix(
            session = userSession,
            loansHtml = loansHtml,
            loans = LoanListParser.parse(loansHtml),
            reservations = reservations,
            reservationListComplete = reservationCount != null &&
                reservationCount == reservations.count { it.state != ReservationState.CANCELLED },
        )
    }

    private data class ShelfSyncResult(
        val shelves: List<com.fallgist.nishinomiyalibrary.domain.model.Shelf>,
        val shelfItems: List<com.fallgist.nishinomiyalibrary.domain.model.ShelfItem>,
    )

    private data class AuthenticatedUserPrefix(
        val session: LicsXpSession,
        val loansHtml: String,
        val loans: List<com.fallgist.nishinomiyalibrary.domain.model.Loan>,
        val reservations: List<com.fallgist.nishinomiyalibrary.domain.model.Reservation>,
        val reservationListComplete: Boolean,
    )

    /**
     * 新しい履歴だけを返す。既知キーなしの初回は最終ページまで取得し、
     * 既知キーありの差分同期では先頭から既知行を検出した時点で停止する。
     */
    private suspend fun fetchReadingRecords(
        session: LicsXpSession,
        knownKeys: Set<ReadingRecordKey>,
    ): List<ReadingRecord> {
        var currentStartIndex = 0
        val visitedStartIndexes = mutableSetOf(currentStartIndex)
        openUserPage(session, "usrread", mapOf("initFlag" to "0"))
        // 表示件数はフォームの rowsPerPage 送信でしか変わらない(クエリの pagingMax は無視される)
        val listTokens = session.requireTokens()
        var pageHtml = session.post(
            path = "WOpacUsrReadListAction.do",
            form = FormBody.Builder()
                .add("hash", listTokens.hash)
                .add("gamenid", listTokens.gamenId)
                .add("rowsPerPage", USR_READ_PAGE_SIZE.toString())
                .build(),
        )
        requireNotMaintenance(pageHtml)
        session.updateTokens(pageHtml)
        val fetched = mutableListOf<ReadingRecord>()

        historyPages@ while (true) {
            val page = UsrReadListParser.parse(pageHtml, currentStartIndex)
            for (record in page.records) {
                if (knownKeys.isNotEmpty() && ReadingRecordKey(record.tilcod, record.loanDate) in knownKeys) {
                    // 新しい順の一覧では、ここより後ろは既知領域として扱う。
                    break@historyPages
                }
                fetched += record
            }
            val nextStartIndex = page.nextStartIndex ?: break
            // サイトの異常なページリンクで同じページを周回しない。
            if (!visitedStartIndexes.add(nextStartIndex)) break

            val tokens = session.requireTokens()
            pageHtml = session.get(
                path = "WOpacUsrReadListAction.do",
                query = mapOf(
                    "sortKey" to "KASYMD",
                    "isAsc" to "false",
                    "startIndex" to nextStartIndex.toString(),
                    "hash" to tokens.hash,
                ),
            )
            requireNotMaintenance(pageHtml)
            session.updateTokens(pageHtml)
            currentStartIndex = nextStartIndex
        }
        return fetched
            .asSequence()
            .distinctBy { record -> ReadingRecordKey(record.tilcod, record.loanDate) }
            .toList()
    }

    private suspend fun openUserPage(
        session: LicsXpSession,
        gamen: String,
        additionalQuery: Map<String, String> = emptyMap(),
    ): String {
        val tokens = session.requireTokens()
        val html = session.post(
            path = "WOpacMnuTopToPwdLibraryAction.do",
            query = mapOf("gamen" to gamen) + additionalQuery,
            form = tokenForm(tokens),
        )
        requireNotMaintenance(html)
        session.updateTokens(html)
        return html
    }

    private fun tokenForm(tokens: com.fallgist.nishinomiyalibrary.data.remote.licsxp.parser.PageTokens): FormBody =
        FormBody.Builder()
            .add("hash", tokens.hash)
            .add("gamenid", tokens.gamenId)
            .build()

    /**
     * j_security_check は画面遷移用の中継HTMLを返すため、本文では認証状態を判定しない。
     * 続くメニュー画面だけを認証結果の根拠にする。
     */
    private fun classifyLoginMenu(html: String) {
        val document = Jsoup.parse(html)
        if (document.selectFirst("#stat-login") != null) return
        val hasLogoutElement = document.select("a, [id], [class]").any { element ->
            element.id().contains("logout", ignoreCase = true) ||
                element.attr("class").contains("logout", ignoreCase = true) ||
                (element.tagName() == "a" && (
                    element.text().contains("ログアウト") ||
                        element.text().contains("logout", ignoreCase = true) ||
                        element.attr("href").contains("logout", ignoreCase = true)
                    ))
        }
        if (hasLogoutElement) {
            return
        }
        if (document.selectFirst("input[name=j_password], input[name=j_username], form[action*=j_security_check]") != null) {
            throw LibraryError.Auth(memberName = null)
        }
        requireNotMaintenance(html)
        throw ParseException("login", "ログイン後メニューを判定できません")
    }

    private fun requireNotMaintenance(html: String) {
        if (MAINTENANCE_MARKERS.any(html::contains)) throw LibraryError.Maintenance()
    }

    private fun parseStringArray(body: String, screen: String): List<String> {
        val array = try {
            json.parseToJsonElement(body) as? JsonArray
                ?: throw LibraryError.Parse(screen, "JSON配列ではありません")
        } catch (exception: LibraryError.Parse) {
            throw exception
        } catch (exception: Exception) {
            throw LibraryError.Parse(screen, "JSONの解析に失敗しました")
        }
        return array.map { value ->
            val primitive = value as? JsonPrimitive
                ?: throw LibraryError.Parse(screen, "配列要素が文字列ではありません")
            primitive.content
        }
    }

    private fun parseObject(body: String, screen: String): JsonObject = try {
        json.parseToJsonElement(body) as? JsonObject
            ?: throw LibraryError.Parse(screen, "JSONオブジェクトではありません")
    } catch (exception: LibraryError.Parse) {
        throw exception
    } catch (exception: Exception) {
        throw LibraryError.Parse(screen, "JSONの解析に失敗しました")
    }

    private suspend fun <T> mapErrors(block: suspend () -> T): T = try {
        block()
    } catch (exception: LibraryError) {
        throw exception
    } catch (exception: ParseException) {
        throw LibraryError.Parse(exception.screen, exception.reason)
    }

    private companion object {
        const val SEARCH_PAGE_SIZE = 20
        /** 並べ替えの向きを合わせるために同じキーを送る最大回数(昇順→降順で2回)。 */
        const val MAX_SORT_ATTEMPTS = 2
        const val USR_READ_PAGE_SIZE = 100
        val MAINTENANCE_MARKERS = listOf("メンテナンス中", "メンテナンスのため", "システムメンテナンス", "ただいまメンテナンス")
    }
}
