package dev.mandel.layer.totp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class IconsTest {

    private val iconsDir: File by lazy {
        // Gradle runs unit tests with the module directory as cwd; also allow the project root.
        listOf("src/main/assets/icons", "totp/src/main/assets/icons")
            .map(::File).firstOrNull { File(it, "index.json").isFile }
            ?: error("assets/icons/index.json not found; run totp/tools/build-icons.sh")
    }

    private val realIndex: Map<String, String> by lazy {
        val json = JSONObject(File(iconsDir, "index.json").readText())
        // keys() rather than keySet(): the android.jar org.json API only has keys().
        val m = HashMap<String, String>()
        for (k in json.keys()) m[k] = json.getString(k)
        m
    }

    private fun assertResolves(expectedFile: String, issuer: String, label: String = "") {
        val file = matchIcon(realIndex, issuer, label)
        assertEquals("issuer=\"$issuer\" label=\"$label\"", expectedFile, file)
        assertTrue("$file missing from assets", File(iconsDir, file!!).isFile)
    }

    @Test
    fun indexEntriesPointAtExistingFiles() {
        assertTrue(realIndex.size > 500)
        for ((key, file) in realIndex) {
            assertEquals("key not normalised: $key", normalizeIssuer(key), key)
            assertTrue("$key -> $file missing", File(iconsDir, file).isFile)
        }
    }

    @Test
    fun commonIssuersResolve() {
        assertResolves("github.webp", "GitHub")
        assertResolves("google.webp", "Google")
        assertResolves("microsoft.webp", "Microsoft")
        assertResolves("amazon.webp", "Amazon")
        assertResolves("amazon.webp", "amazon.com")
        assertResolves("amazonwebservices.webp", "Amazon Web Services")
        assertResolves("amazonwebservices.webp", "AWS")
        assertResolves("dropbox.webp", "Dropbox")
        assertResolves("discord.webp", "Discord")
        assertResolves("twitter.webp", "Twitter")
        assertResolves("twitter.webp", "X")
        assertResolves("facebook.webp", "Facebook")
        assertResolves("apple.webp", "Apple")
        assertResolves("proton.webp", "Proton")
        assertResolves("proton.webp", "ProtonMail")
        assertResolves("bitwarden.webp", "Bitwarden")
        assertResolves("gitlab.webp", "GitLab")
        assertResolves("cloudflare.webp", "Cloudflare")
        assertResolves("coinbase.webp", "Coinbase")
        assertResolves("paypal.webp", "PayPal")
        assertResolves("slack.webp", "Slack")
        assertResolves("reddit.webp", "Reddit")
    }

    @Test
    fun realWorldIssuerSpellings() {
        assertResolves("github.webp", "github.com")
        assertResolves("google.webp", "accounts.google.com")
        assertResolves("google.webp", "Google Workspace")
        assertResolves("microsoft.webp", "Microsoft Account")
        assertResolves("github.webp", "GitHub, Inc.")
        assertResolves("dropbox.webp", "www.dropbox.com")
        assertResolves("github.webp", "", "GitHub:someone")
        assertResolves("gitlab.webp", "", "me@gitlab.com")
    }

    @Test
    fun unknownIssuerWithWebmailLabelGetsNoLogo() {
        assertNull(matchIcon(realIndex, "Tiny Local Credit Union", "me@gmail.com"))
        assertNull(matchIcon(realIndex, "", ""))
    }

    private val synthetic = mapOf(
        "acme" to "acme.webp",
        "acmecloud" to "acmecloud.webp",
        "globex" to "globex.webp",
        "initech" to "initech.webp",
        "hp" to "hp.webp",
        "x" to "x.webp",
    )

    @Test
    fun exactNormalisedMatchWinsOverFirstWord() {
        assertEquals("acmecloud.webp", matchIcon(synthetic, "Acme Cloud", ""))
        assertEquals("acmecloud.webp", matchIcon(synthetic, "  ACME-cloud ", ""))
    }

    @Test
    fun suffixesAndPrefixesAreStripped() {
        assertEquals("globex.webp", matchIcon(synthetic, "Globex Inc.", ""))
        assertEquals("globex.webp", matchIcon(synthetic, "Globex, LLC", ""))
        assertEquals("globex.webp", matchIcon(synthetic, "globex.com", ""))
        assertEquals("globex.webp", matchIcon(synthetic, "www.globex.com", ""))
        assertEquals("globex.webp", matchIcon(synthetic, "Globex Accounts", ""))
        assertEquals("globex.webp", matchIcon(synthetic, "Globex Login", ""))
        assertEquals("globex.webp", matchIcon(synthetic, "login.globex.net", ""))
        assertEquals("hp.webp", matchIcon(synthetic, "HP Inc", ""))
        assertEquals("x.webp", matchIcon(synthetic, "X Corp", ""))
        // "inc" inside a word is not a suffix
        assertNull(matchIcon(synthetic, "Zinc", ""))
    }

    @Test
    fun firstWordFallback() {
        assertEquals("initech.webp", matchIcon(synthetic, "Initech Payroll Portal", ""))
        // first words shorter than 3 characters are not guessed from
        assertNull(matchIcon(synthetic, "HP Smart Printing Portal", ""))
    }

    @Test
    fun emailDomainInLabel() {
        // Only when there's no issuer: a work login at another service isn't that employer's account.
        assertNull(matchIcon(synthetic, "Okta", "peter@initech.com"))
        assertEquals("initech.webp", matchIcon(synthetic, "", "peter@initech.co.uk"))
        assertEquals("initech.webp", matchIcon(synthetic, "", "peter@mail.initech.com"))
        // generic mailbox providers say nothing about the service
        val withGmail = synthetic + ("gmail" to "gmail.webp")
        assertNull(matchIcon(withGmail, "Unknown", "peter@gmail.com"))
        assertNull(matchIcon(synthetic, "Unknown", "not-an-email"))
    }

    @Test
    fun issuerTakesPriorityOverLabel() {
        assertEquals("globex.webp", matchIcon(synthetic, "Globex", "peter@initech.com"))
    }

    @Test
    fun noMatch() {
        assertNull(matchIcon(synthetic, "Umbrella", "alice"))
        assertNull(matchIcon(emptyMap(), "Acme", "a@acme.com"))
    }
}
