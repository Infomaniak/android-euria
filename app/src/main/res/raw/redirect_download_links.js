// WebView bypasses shouldOverrideUrlLoading for download links. Navigate normally
// so the native downloader can attach the authorization header.
(() => {
    if (window.__euriaDownloadLinksHooked) return;
    window.__euriaDownloadLinksHooked = true;

    document.addEventListener("click", (event) => {
        const link = event.target.closest?.("a[download][href]");
        if (!link) return;
        const url = new URL(link.href);
        if (!url.pathname.endsWith("/download")) return;
        event.preventDefault();
        if (link.download && url.origin === window.location.origin) {
            url.hash = `euria-filename=${encodeURIComponent(link.download)}`;
        }
        window.location.href = url.href;
    }, true);
})();
