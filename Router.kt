package home.router

import android.util.Base64
import okhttp3.*
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

data class Device(val ip: String, val mac: String, val port: String, val online: Boolean,
                  val link: String, val time: String, val host: String)

class LoginRejected : IOException("Login not accepted. Check the password, close other router sessions, then save again. No automatic retry, to avoid a lockout.")

class Router(private val host: String, private val user: String, private val pass: String) {
    private val http = OkHttpClient.Builder().followRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(10, TimeUnit.SECONDS).build()
    private var cookie: String? = null
    private var rejected = false
    var info = "Model and firmware not reported yet"; private set

    init {
        // Digits and dots only, so no DNS lookup, and private ranges only.
        require(host.matches(Regex("[0-9.]+")) &&
            InetAddress.getByName(host).isSiteLocalAddress) { "Router address must be a private IPv4 address" }
    }

    private fun call(path: String, form: FormBody? = null): String {
        val req = Request.Builder().url("http://$host$path")
            .header("Referer", "http://$host/")
            .header("Cookie", cookie ?: "Cookie=body:Language:english:id=-1")
        if (form != null) req.post(form)
        http.newCall(req.build()).execute().use { r ->
            r.headers("Set-Cookie").firstOrNull { it.startsWith("Cookie=") }
                ?.let { cookie = it.substringBefore(';') }
            return r.body!!.string().removePrefix("\uFEFF")
        }
    }

    private fun login() {
        if (rejected) throw LoginRejected()
        cookie = null
        val page = call("/")
        val token = call("/asp/GetRandCount.asp", FormBody.Builder().build()).trim()
        // Never send the password to something that doesn't speak this protocol.
        if (!token.matches(Regex("[0-9a-fA-F]{32,}")))
            throw IOException("Unexpected login protocol at $host. Password was not sent.")
        call("/login.cgi", FormBody.Builder()
            .add("UserName", user)
            .add("PassWord", Base64.encodeToString(pass.toByteArray(), Base64.NO_WRAP))
            .add("Language", "english")
            .add("x.X_HW_Token", token).build())
        if (cookie == null) { rejected = true; throw LoginRejected() }
        val detail = runCatching { call("/html/ssmp/deviceinfo/deviceinfo.asp") }.getOrDefault("")
        val model = Regex("DN8245V[-\\w]*").find(page + detail)?.value
        val firmware = Regex("V\\dR\\d{3}C\\d{2}S\\w+").find(detail)?.value
        info = "${model ?: "Model not confirmed"} · ${firmware ?: "firmware not found"}"
    }

    private fun fetch() = call("/html/bbsp/common/GetLanUserDevInfo.asp", FormBody.Builder().build())

    @Synchronized fun devices(): List<Device> {
        if (cookie == null) login()
        var body = fetch()
        if ("USERDevice" !in body) { login(); body = fetch() }   // expired: renew once
        if ("USERDevice" !in body) throw IOException("No device list. This firmware may use a different page.")
        return parse(body)
    }

    @Synchronized fun logout() {
        if (cookie != null) runCatching { call("/asp/Logout.asp") }
        cookie = null
    }

    private fun parse(body: String): List<Device> =
        Regex("new USERDevice(?:New)?\\((.*?)\\)\\s*[,;]").findAll(body).mapNotNull { m ->
            val a = Regex("\"((?:\\\\.|[^\"\\\\])*)\"").findAll(m.groupValues[1])
                .map { unescape(it.groupValues[1]) }.toList()
            if (a.size < 9 || !a[2].matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))) null
            else Device(a[1], a[2].uppercase(), a[3], a[5].equals("online", true), a[6], a[7], a[8])
        }.groupBy { it.mac }.map { (_, rows) -> rows.firstOrNull { it.online } ?: rows.first() }

    private fun unescape(s: String) = Regex("\\\\x([0-9a-fA-F]{2})")
        .replace(s) { it.groupValues[1].toInt(16).toChar().toString() }
}
