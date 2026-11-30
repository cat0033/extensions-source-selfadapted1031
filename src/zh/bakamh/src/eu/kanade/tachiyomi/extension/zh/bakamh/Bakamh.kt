package eu.kanade.tachiyomi.extension.zh.bakamh

import eu.kanade.tachiyomi.multisrc.madara.Madara
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.utils.asJsoup
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

@Source
abstract class Bakamh : Madara() {
    override val chapterDateFormat = DateTimeFormatter.ofPattern("yyyy 年 M 月 d 日", Locale.CHINESE)

    // 禁用会导致跳转到 /?p=11623 (404页面未找到) 的 PostId 模式
    override val supportsPostId get() = false
    override val supportsFilterFetching get() = false
    override val supportsRelatedMangas get() = false

    override fun OkHttpClient.Builder.configureClient() = apply {
        // 移除 UserAgentClientHintsInterceptor，防止伪造的 Sec-CH-UA 导致 WebView 过了 Cloudflare 后 Cookie 依然失效
        addInterceptor(BtWafInterceptor())
        rateLimit(2)
    }

    override fun Headers.Builder.configureHeaders() = apply {
        add("Accept-Language", "zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7")
    }

    override fun getHomeUrl() = "$baseUrl/rankings/"

    // 热门使用不跳盾的“排行页” (/rankings/)，最新使用“新作页” (/new-manhwa/)
    override suspend fun getPopularManga(page: Int) = fetchDirectoryPage(page, "rankings")

    override suspend fun getLatestUpdates(page: Int) = fetchDirectoryPage(page, "new-manhwa")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) {
            return fetchDirectoryPage(page, "rankings")
        }
        val url = "$baseUrl/".toHttpUrl().newBuilder().apply {
            if (page > 1) {
                addPathSegment("page")
                addPathSegment(page.toString())
                addPathSegment("")
            }
            addQueryParameter("s", query)
            addQueryParameter("post_type", "wp-manga")
        }.build()

        val rawDoc = client.get(url, headers).asJsoup()
        return parseMangaListDocument(ensureDecrypted(rawDoc))
    }

    private suspend fun fetchDirectoryPage(page: Int, directory: String): MangasPage {
        val url = "$baseUrl/$directory/".toHttpUrl().newBuilder().apply {
            if (page > 1) {
                addPathSegment("page")
                addPathSegment(page.toString())
                addPathSegment("")
            }
        }.build()

        val rawDoc = client.get(url, headers).asJsoup()
        return parseMangaListDocument(ensureDecrypted(rawDoc))
    }

    private fun parseMangaListDocument(doc: Document): MangasPage {
        // 同时兼容排行页 (mkjp-rk__card)、搜索页 (mkjp-sr__item)、新作/分类列表页 (mkjp-ml__item / page-item-detail)
        val items = doc.select(
            "div.mkjp-rk__panel article.mkjp-rk__card, " +
                "article.mkjp-sr__item, " +
                "article.mkjp-ml__item, " +
                "div.page-item-detail, " +
                "div.c-tabs-item__content",
        )
        val mangas = items.mapNotNull { element ->
            val titleLink = element.selectFirst(
                "h3.mkjp-rk__name a, " +
                    "h3.mkjp-sr__title a, " +
                    "h3.mkjp-ml__title a, " +
                    "div.post-title a, " +
                    "h3 a, h5 a",
            ) ?: return@mapNotNull null
            val href = titleLink.absUrl("href").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val mangaPath = href.toHttpUrl().encodedPath
            val img = element.selectFirst(
                "a.mkjp-rk__cover img, " +
                    "a.mkjp-sr__cover img, " +
                    "a.mkjp-ml__cover img, " +
                    "div.item-thumb img, " +
                    "div.c-image-hover img, " +
                    "img",
            )
            val thumbUrl = img?.let {
                it.attr("abs:data-src").ifEmpty {
                    it.attr("abs:data-lazy-src").ifEmpty {
                        it.attr("abs:data-original").ifEmpty {
                            it.attr("abs:src")
                        }
                    }
                }.trim()
            }
            SManga.create().apply {
                this.url = mangaPath
                title = titleLink.text().trim()
                thumbnail_url = thumbUrl
                memo = mangaMemo(mangaPath, emptyList())
            }
        }

        val hasNextPage = doc.selectFirst(
            "div.mkjp-rk__panel a.nextpostslink, a.nextpostslink, a.next, div.nav-previous a, a[rel=next]",
        ) != null
        return MangasPage(mangas, hasNextPage)
    }

    // 统一将纯数字 ID 或旧版 /manga/ 路径修正为新站合法的 /manhwa/ 路径
    private fun resolveMangaPath(manga: SManga): String {
        val raw = memoPath(manga)?.takeIf { it.isNotBlank() } ?: manga.url
        return when {
            raw.all(Char::isDigit) && raw.isNotEmpty() -> "/manhwa/$raw/"
            raw.startsWith("/manga/") -> raw.replaceFirst("/manga/", "/manhwa/")
            raw.startsWith("http") -> raw.toHttpUrl().encodedPath.replaceFirst("/manga/", "/manhwa/")
            !raw.startsWith("/") -> "/manhwa/${raw.trim('/')}/"
            else -> raw
        }.lowercase()
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl${resolveMangaPath(manga)}"

    // 直接请求真实的 /manhwa/xxxx/ 详情页，杜绝父类跳往 /?p=xxxx 导致 404
    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val mangaPath = resolveMangaPath(manga)
        val url = "$baseUrl$mangaPath"
        val rawDoc = client.get(url, headers).asJsoup()
        val document = ensureDecrypted(rawDoc)
        val resolvedId = mangaPath.trim('/').substringAfterLast('/')

        val updatedManga = parseDetails(document, resolvedId, mangaPath).apply {
            this.url = mangaPath
            this.memo = mangaMemo(mangaPath, emptyList())
        }
        val updatedChapters = if (fetchChapters) {
            parseChapterList(document, mangaPath)
        } else {
            chapters
        }
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    // 适配新站 miwumh.com 的漫画详情页选择器
    override val mangaDetailsSelectorTitle = "h1.mkjp-mh__title, div.post-title h3, div.post-title h1, #manga-title > h1"
    override val mangaDetailsSelectorAuthor = "p.mkjp-mh__by a, div.author-content > a, div.manga-authors > a"
    override val mangaDetailsSelectorDescription = "div.mkjp-summary__text, div.description-summary div.summary__content, div.summary_content div.post-content_item > h5 + div, div.summary_content div.manga-excerpt"
    override val mangaDetailsSelectorThumbnail = "div.mkjp-mh__cover img, div.summary_image img"
    override val mangaDetailsSelectorGenre = "span.mkjp-mh__genres a, div.genres-content a"
    override val mangaDetailsSelectorStatus = "span.mkjp-mh__badge, .post-content_item:contains(状态) .summary-content"

    override val completedStatus = arrayOf("completed", "已完结", "完结")
    override val hiatusStatus = arrayOf("on hold", "hiatus", "休刊")
    override val cancelledStatus = arrayOf("canceled", "cancelled", "停刊")

    override fun chapterListSelector() = "ul.version-chap > li:not(.chapter-bookmark)"
    override val chapterUrlSelector = "span.mkjp-chapter__text a, a:not(.mkjp-chapter__thumb)"
    override val chapterDateSelector = "span.chapter-release-date i"

    override fun parseChapterDate(date: String?): Long {
        if (date == null) return 0L
        if (date.contains("刚刚")) return System.currentTimeMillis()
        val normalized = if (date.contains("前")) {
            date.replace("个月", " month ")
                .replace("年", " year ")
                .replace("月", " month ")
                .replace("周", " week ")
                .replace("星期", " week ")
                .replace("天", " day ")
                .replace("小时", " hour ")
                .replace("分钟", " minute ")
                .replace("分", " minute ")
                .replace("秒", " second ")
        } else {
            date
        }
        return super.parseChapterDate(normalized)
    }

    @Volatile
    private var readerScript: ReaderScript? = null

    override suspend fun fetchChapterDocument(chapterUrl: String): Document {
        val rawDoc = super.fetchChapterDocument(chapterUrl)
        val document = ensureDecrypted(rawDoc)

        if (document.selectFirst(READER_CONFIG_SELECTOR) != null) {
            sendReaderBeacon(chapterUrl)
        }

        val hasDirectImages = document.selectFirst("div.reading-content img, div.page-break img") != null
        if (!hasDirectImages) {
            val scriptUrl = document.selectFirst("script#mkjp-reader-window-js")?.absUrl("src")
            if (!scriptUrl.isNullOrEmpty() && readerScript?.url != scriptUrl) {
                runCatching {
                    readerScript = ReaderScript(scriptUrl, client.get(scriptUrl).body.string())
                }
            }
        }
        return document
    }

    private suspend fun sendReaderBeacon(chapterUrl: String) {
        val headers = headersBuilder().set("Referer", chapterUrl).build()
        val body = FormBody.Builder().add("action", "mkjp_rv").build()
        client.post("$baseUrl/wp-admin/admin-ajax.php", headers, body, ensureSuccess = false).close()
    }

    override fun parsePages(document: Document): List<Page> {
        val doc = ensureDecrypted(document)

        doc.selectFirst(".mkjp-ea-lock__title")?.let { title ->
            val needsLogin = doc.selectFirst(".mkjp-ea-lock [data-target='#form-login']") != null
            error(if (needsLogin) "需在 WebView 中登录，账号有封禁风险" else title.text())
        }
        doc.selectFirst(".mkjp-tool-warning")?.let { error(it.text()) }

        val pages = doc.select("div.reading-content img, div.page-break img, img.wp-manga-chapter-img").mapNotNull { img ->
            val url = img.attr("abs:data-src").ifEmpty {
                img.attr("abs:data-manga-src").ifEmpty {
                    img.attr("abs:data-original").ifEmpty {
                        img.attr("abs:data-lazy-src").ifEmpty {
                            img.attr("abs:src")
                        }
                    }
                }
            }.trim()
            url.takeIf { it.isNotEmpty() && !it.startsWith("data:") && !it.contains("placeholder") }
        }

        if (pages.isNotEmpty()) {
            return pages.mapIndexed { index, url -> Page(index, doc.location(), url) }
        }

        val config = doc.selectFirst(READER_CONFIG_SELECTOR)?.data()
        val slots = doc.select(READER_SLOT_SELECTOR).size
        if (!config.isNullOrEmpty() && slots > 0 && readerScript != null) {
            val scriptUrls = runCatching { readerScript!!.pageUrls(config, slots) }.getOrNull()
            if (!scriptUrls.isNullOrEmpty()) {
                return scriptUrls.mapIndexed { index, url -> Page(index, doc.location(), url) }
            }
        }

        error(
            "Failed to read the page list: [Title='${doc.title()}'] [HTML len=${doc.html().length}] " +
                "[Images found=${doc.select("img").size}] [IsWAF=${doc.html().contains("raw_key")}] " +
                "[DecryptErr='$lastDecryptError']",
        )
    }

    private fun ensureDecrypted(document: Document): Document {
        val html = document.html()
        if (html.contains("raw_key") && html.contains("encrypted")) {
            val decrypted = decryptBtWaf(html)
            if (!decrypted.isNullOrEmpty()) {
                return Jsoup.parse(decrypted, document.location())
            }
        }
        return document
    }

    private class BtWafInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val response = chain.proceed(request)

            // 仅处理 200 OK 的响应，绝不触碰 403/503 的 Cloudflare 验证响应
            if (response.code != 200) {
                return response
            }

            val contentType = response.body.contentType()
            val subtype = contentType?.subtype?.lowercase(Locale.ROOT)
            if (subtype != null && subtype != "html" && subtype != "xhtml+xml") {
                return response
            }

            val bodyString = response.body.string()
            if (!bodyString.contains("raw_key") || !bodyString.contains("encrypted")) {
                return response.newBuilder()
                    .body(bodyString.toResponseBody(contentType))
                    .build()
            }

            val decryptedHtml = decryptBtWaf(bodyString) ?: bodyString
            return response.newBuilder()
                .body(decryptedHtml.toResponseBody(contentType))
                .build()
        }
    }

    companion object {
        @Volatile
        var lastDecryptError: String? = null

        fun decryptBtWaf(html: String): String? {
            return try {
                val rawKey = extractRawKey(html) ?: error("raw_key not found")
                val iv = extractIv(html) ?: error("iv not found")
                val tag = extractTag(html)
                val ciphertext = extractEncryptedHex(html) ?: error("encrypted hex not found")

                val keySpec = SecretKeySpec(rawKey, "AES")
                var decryptedBytes: ByteArray? = null

                if (tag != null && iv.size == 12) {
                    runCatching {
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, iv))
                        decryptedBytes = cipher.doFinal(ciphertext + tag)
                    }
                }

                if (decryptedBytes == null && iv.size == 16) {
                    runCatching {
                        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv))
                        val candidate = cipher.doFinal(ciphertext)
                        if (candidate.isValidHtml()) decryptedBytes = candidate
                    }
                }

                if (decryptedBytes == null && iv.size == 16) {
                    runCatching {
                        val alignedCiphertext = if (ciphertext.size % 16 != 0) {
                            val padLen = 16 - (ciphertext.size % 16)
                            ciphertext + ByteArray(padLen)
                        } else {
                            ciphertext
                        }
                        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                        cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv))
                        val candidate = cipher.doFinal(alignedCiphertext)
                        if (candidate.isValidHtml()) decryptedBytes = candidate
                    }
                }

                if (decryptedBytes == null && iv.size == 16) {
                    runCatching {
                        val cipher = Cipher.getInstance("AES/CFB/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv))
                        val candidate = cipher.doFinal(ciphertext)
                        if (candidate.isValidHtml()) decryptedBytes = candidate
                    }
                }

                if (decryptedBytes == null) {
                    error("All AES algorithms failed (keySize=${rawKey.size}, ivSize=${iv.size}, cipherSize=${ciphertext.size})")
                }

                lastDecryptError = null
                String(decryptedBytes!!, Charsets.UTF_8)
            } catch (e: Throwable) {
                lastDecryptError = "${e.javaClass.simpleName}: ${e.message}"
                null
            }
        }

        private fun ByteArray.isValidHtml(): Boolean {
            val head = String(this.take(200).toByteArray(), Charsets.UTF_8).lowercase(Locale.ROOT)
            return head.contains("<html") || head.contains("<!doctype") || head.contains("<div") || head.contains("<head")
        }

        private fun extractRawKey(html: String): ByteArray? {
            val idx = html.indexOf("raw_key").takeIf { it != -1 } ?: return null
            val start = html.indexOf('[', idx).takeIf { it != -1 } ?: return null
            val end = html.indexOf(']', start).takeIf { it != -1 } ?: return null
            val bytes = html.substring(start + 1, end).split(",")
                .mapNotNull { it.trim().toIntOrNull()?.toByte() }
                .toByteArray()
            return bytes.takeIf { it.size == 16 || it.size == 24 || it.size == 32 }
        }

        private fun extractIv(html: String): ByteArray? {
            val idx = html.indexOf("var iv").takeIf { it != -1 }
                ?: html.indexOf("iv = new Uint8Array").takeIf { it != -1 }
                ?: html.indexOf("iv=new Uint8Array").takeIf { it != -1 }
                ?: html.indexOf("iv = [").takeIf { it != -1 }
                ?: html.indexOf("iv=[").takeIf { it != -1 }
                ?: html.indexOf("iv=").takeIf { it != -1 }
                ?: return null
            val start = html.indexOf('[', idx).takeIf { it != -1 } ?: return null
            val end = html.indexOf(']', start).takeIf { it != -1 } ?: return null
            val bytes = html.substring(start + 1, end).split(",")
                .mapNotNull { it.trim().toIntOrNull()?.toByte() }
                .toByteArray()
            return bytes.takeIf { it.size == 12 || it.size == 16 }
        }

        private fun extractTag(html: String): ByteArray? {
            val idx = html.indexOf("var tag").takeIf { it != -1 }
                ?: html.indexOf("tag = new Uint8Array").takeIf { it != -1 }
                ?: html.indexOf("tag=new Uint8Array").takeIf { it != -1 }
                ?: html.indexOf("tag = [").takeIf { it != -1 }
                ?: html.indexOf("tag=[").takeIf { it != -1 }
                ?: return null
            val start = html.indexOf('[', idx).takeIf { it != -1 } ?: return null
            val end = html.indexOf(']', start).takeIf { it != -1 } ?: return null
            val bytes = html.substring(start + 1, end).split(",")
                .mapNotNull { it.trim().toIntOrNull()?.toByte() }
                .toByteArray()
            return bytes.takeIf { it.size == 16 }
        }

        private fun extractEncryptedHex(html: String): ByteArray? {
            val idx = html.indexOf("encrypted").takeIf { it != -1 } ?: return null
            val q1 = html.indexOf('"', idx).takeIf { it != -1 } ?: html.indexOf('\'', idx).takeIf { it != -1 } ?: return null
            val quoteChar = html[q1]
            val q2 = html.indexOf(quoteChar, q1 + 1).takeIf { it != -1 } ?: return null
            val hex = html.substring(q1 + 1, q2).filter { !it.isWhitespace() }
            if (hex.length < 32) return null
            val validLen = if (hex.length % 2 != 0) hex.length - 1 else hex.length
            return ByteArray(validLen / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
    }
}
