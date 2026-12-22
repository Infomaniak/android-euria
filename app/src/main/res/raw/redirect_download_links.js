// WebView bypasses shouldOverrideUrlLoading for download links. Navigate normally
// so the native downloader can attach the authorization header.
(() => {
    const trustedOrigin = "__EURIA_ORIGIN__";
    if (window !== window.top || window.location.origin !== trustedOrigin) return;
    if (window.__euriaDownloadLinksHooked) return;
    window.__euriaDownloadLinksHooked = true;

    document.addEventListener("click", (event) => {
        const link = event.target.closest?.("a[download][href]");
        if (!link) return;
        const url = new URL(link.href);
        if (url.protocol !== "https:" || url.origin !== trustedOrigin || !url.pathname.endsWith("/download")) return;
        if (url.username || url.password) return;
        if (event.defaultPrevented) return;
        event.preventDefault();
        if (!event.isTrusted || navigator.userActivation?.isActive === false) return;
        if (link.download) {
            url.hash = `euria-filename=${encodeURIComponent(link.download)}`;
        }
        // Navigate synchronously so WebView can verify the original gesture.
        window.location.href = url.href;
    }, true);
})();
