package dev.mandel.layer.leaf.catalog

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.readium.r2.opds.OPDS1Parser
import org.readium.r2.opds.OPDS2Parser
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.opds.images
import org.readium.r2.shared.util.Url

data class Source(val id: String, val name: String, val origin: String, val endpoint: String = "")
data class Connection(val url: String, val user: String = "", val password: String = "") {
    val origin get() = secure(url).origin
}
val defaults = listOf(
    Source("gutenberg", "Project Gutenberg", "https://www.gutenberg.org", "https://www.gutenberg.org/ebooks/search.opds/"),
    Source("standard", "Standard Ebooks", "https://standardebooks.org", "https://standardebooks.org/feeds/opds"),
)
data class Entry(val title: String, val author: String = "", val description: String = "", val cover: String? = null,
                 val files: List<Pair<String,String>> = emptyList(), val page: String? = null, val section: String = "")
data class CatalogPage(val title: String, val entries: List<Entry>, val search: String?, val next: String?,
                       val cached: Boolean = false)

val HttpUrl.origin get() = newBuilder().encodedPath("/").query(null).fragment(null).build().toString().trimEnd('/')
fun secure(url: String) = url.toHttpUrl().also {
    require(it.isHttps && it.username.isEmpty() && it.password.isEmpty())
}
fun publicUrl(url: String) = runCatching {
    val link = secure(url)
    link.query == null && link.fragment == null && link.encodedPath in setOf("/", "/opds", "/opds/", "/feeds/opds")
}.getOrDefault(false)

fun searchUrl(base: String, template: String, terms: String): String {
    val encoded = java.net.URLEncoder.encode(terms, "UTF-8").replace("+", "%20")
    val expanded = template.replace("{?searchTerms}", "?searchTerms=$encoded")
        .replace("{searchTerms}", encoded).replace("{searchTerms?}", encoded)
        .replace(Regex("""\{[^}]+\?}"""), "")
    require(expanded != template && '{' !in expanded)
    return secure(requireNotNull(secure(base).resolve(expanded)).toString()).toString()
}

fun parsePage(data: ByteArray, address: String): CatalogPage {
    val base = requireNotNull(Url(address))
    val body = data.decodeToString().trimStart('\uFEFF', ' ', '\n', '\r', '\t')
    val subtitles = mutableMapOf<String, String>()
    val result = if (body.startsWith("{")) OPDS2Parser.parse(data, base) else {
        require(!body.contains("<!DOCTYPE", true) && !body.contains("<!ENTITY", true))
        val root = Jsoup.parse(body, "", Parser.xmlParser()).children().first()
        require(root?.tagName()?.substringAfter(':') in setOf("feed", "entry"))
        // Gutenberg puts the author of navigation entries in Atom's plain-text content.
        for (entry in root!!.select("entry")) {
            val href = entry.selectFirst("link[rel=subsection]")?.attr("href") ?: continue
            val text = entry.selectFirst("content[type=text]")?.text() ?: continue
            val key = secure(address).resolve(href)?.toString() ?: continue
            subtitles[key] = text
        }
        OPDS1Parser.parse(data, base)
    }
    val feed = result.feed
    val items = mutableListOf<Entry>()
    fun Link.address(): String? = url(base).toString().toHttpUrlOrNull()?.let {
        it.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }?.toString()
    }
    fun navigation(links: List<Link>, section: String = "") {
        for (link in links) link.address()?.let { items.add(Entry(link.title ?: "Browse", subtitles[it].orEmpty(), page = it, section = section)) }
    }
    fun publication(pub: Publication, group: String = "") {
        val files = pub.links.mapNotNull { link ->
            if (link.rels.none { it in setOf("http://opds-spec.org/acquisition", "http://opds-spec.org/acquisition/open-access") })
                return@mapNotNull null
            val format = when (link.mediaType?.toString()?.substringBefore(';')) {
                "application/epub+zip" -> "EPUB"
                "application/pdf" -> "PDF"
                else -> return@mapNotNull null
            }
            val label = link.title?.takeIf { it.contains(format, ignoreCase = true) } ?: format
            link.address()?.let { label to it }
        }
        val details = pub.links.firstOrNull { "alternate" in it.rels && it.mediaType.toString().contains("atom") }
        items.add(Entry(pub.metadata.title ?: "Untitled", pub.metadata.authors.joinToString { it.name },
            Jsoup.parse(pub.metadata.description.orEmpty()).text(), pub.images.firstOrNull()?.address(), files,
            if (files.isEmpty()) details?.address() else null, group))
    }
    feed?.let {
        navigation(it.navigation)
        it.facets.forEach { facet -> navigation(facet.links, facet.title) }
        it.publications.forEach { pub -> publication(pub) }
        for (group in it.groups) {
            navigation(group.navigation, group.title)
            group.publications.forEach { pub -> publication(pub, group.title) }
        }
    }
    result.publication?.let { publication(it) }
    val search = feed?.links?.find { "search" in it.rels }
    val next = feed?.links?.find { "next" in it.rels }?.address()
    require(items.isNotEmpty() || search != null || next != null || feed?.title?.isNotEmpty() == true)
    return CatalogPage(feed?.title ?: items.first().title, items,
        search?.let { if (it.href.isTemplated) it.href.toString() else it.address() }, next)
}
