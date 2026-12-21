// WebView bypasses shouldOverrideUrlLoading for download links. Navigate normally
// so the native downloader can attach the authorization header.
(() => {
    if (window.__euriaDownloadLinksHooked) return;
    window.__euriaDownloadLinksHooked = true;

    document.addEventListener("click", (event) => {
        const link = event.target.closest && event.target.closest("a[download][href]");
        if (!link || !new URL(link.href).pathname.endsWith("/download")) return;
        event.preventDefault();
        window.location.href = link.href;
    }, true);
})();
