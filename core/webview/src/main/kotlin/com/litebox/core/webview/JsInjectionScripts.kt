package com.litebox.core.webview

/** Hardened JavaScript polyfills, bridge injection snippets, and RFC 8259 quoting helpers. */
object JsInjectionScripts {
    /** Fallback Chrome major version used when WebView's default UA lacks a `Chrome/<major>.` token. */
    const val DEFAULT_CHROME_MAJOR_VERSION: String = "131"

    private val CHROME_MAJOR_VERSION_REGEX = Regex("""Chrome/([0-9]+)\.""")

    /** Polyfill mapping `navigator.clipboard.writeText` to `document.execCommand("copy")`. */
    val CLIPBOARD_POLYFILL_JS: String = """
        function writeText(str) {
          return new Promise(function(resolve, reject) {
            var success = false;
            function listener(e) {
              e.clipboardData.setData("text/plain", str);
              e.preventDefault();
              success = true;
            }
            document.addEventListener("copy", listener);
            document.execCommand("copy");
            document.removeEventListener("copy", listener);
            success ? resolve() : reject();
          });
        }
        if (!window.navigator.clipboard) {
          window.navigator.clipboard = {};
        }
        window.navigator.clipboard.writeText = writeText;
    """.trimIndent()

    /** Polyfill routing `window.print()` to the `"printing"` `@JavascriptInterface`. */
    const val WINDOW_PRINT_POLYFILL_JS: String =
        "window.print=function(){printing&&printing.print&&printing.print()};"

    /** Script sending the active URL and outer HTML to the `"pageSrc"` `@JavascriptInterface`. */
    const val PAGE_SOURCE_SCRIPT_JS: String =
        "pageSrc&&pageSrc.srcReady&&pageSrc.srcReady(window.location.href,document.documentElement.outerHTML)"

    /** Wraps [scriptBody] inside an immediately invoked function expression. */
    fun wrapIife(scriptBody: String): String = "(function(){$scriptBody})();"

    /** Escapes [value] as an RFC 8259 double-quoted string safe for JS evaluation without `org.json`. */
    fun quoteJsString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\'' -> append("\\u0027")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '<' -> append("\\u003C")
                '>' -> append("\\u003E")
                '\u2028' -> append("\\u2028")
                '\u2029' -> append("\\u2029")
                else -> {
                    if (ch.code < 0x20) {
                        append("\\u")
                        append(ch.code.toString(16).uppercase().padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
        }
        append('"')
    }

    /** Validates a `blob:` URL and builds a JS downloader invoking `window.blobdownloader.onReceiveBlobContents`, or returns `null`. */
    fun buildBlobDownloadScript(blobUrl: String): String? {
        if (blobUrl.any { it == '\r' || it == '\n' || it == '\u0000' }) {
            return null
        }
        val trimmedUrl = blobUrl.trim()
        if (!trimmedUrl.startsWith("blob:", ignoreCase = true) || trimmedUrl.length <= "blob:".length) {
            return null
        }
        val quotedUrl = quoteJsString(trimmedUrl)
        return """
            function initiateBlobDownload(blobUrl) {
              var xhr = new XMLHttpRequest();
              xhr.open('GET', blobUrl, true);
              xhr.responseType = 'blob';
              xhr.onload = function(e) {
                if (this.status == 200) {
                  var reader = new FileReader();
                  reader.onloadend = function() {
                    window.blobdownloader.onReceiveBlobContents(blobUrl, reader.result);
                  };
                  reader.readAsDataURL(this.response);
                }
              };
              xhr.send();
            }
            initiateBlobDownload($quotedUrl);
        """.trimIndent()
    }

    /** Extracts the Chrome major version token from [defaultUserAgent], falling back to [DEFAULT_CHROME_MAJOR_VERSION]. */
    fun extractChromeMajorVersion(defaultUserAgent: String?): String {
        if (defaultUserAgent.isNullOrBlank()) {
            return DEFAULT_CHROME_MAJOR_VERSION
        }
        return CHROME_MAJOR_VERSION_REGEX.find(defaultUserAgent)
            ?.groupValues
            ?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_CHROME_MAJOR_VERSION
    }
}
