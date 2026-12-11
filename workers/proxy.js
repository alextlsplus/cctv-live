// Cloudflare Workers HLS 反代脚本
// 用法：https://你的Worker域名/?token=cctv2026&url=<URL 编码后的原始 m3u8 地址>
// 可选：&referer=<URL 编码后的 Referer>
const ACCESS_TOKEN = "cctv2026";

export default {
  async fetch(request) {
    if (request.method === "OPTIONS") {
      return new Response(null, {
        headers: {
          "Access-Control-Allow-Origin": "*",
          "Access-Control-Allow-Methods": "GET, HEAD, OPTIONS",
          "Access-Control-Allow-Headers": "*",
        },
      });
    }

    const reqUrl = new URL(request.url);
    const token = reqUrl.searchParams.get("token");
    const targetParam = reqUrl.searchParams.get("url");

    if (ACCESS_TOKEN && token !== ACCESS_TOKEN) {
      return new Response("Forbidden: Invalid token", { status: 403 });
    }
    if (!targetParam) {
      return new Response("Missing 'url' query parameter", { status: 400 });
    }

    let targetUrl;
    try {
      targetUrl = new URL(targetParam);
    } catch {
      return new Response("Invalid target URL", { status: 400 });
    }

    const forwardHeaders = new Headers();
    forwardHeaders.set(
      "User-Agent",
      request.headers.get("User-Agent") ||
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    );
    forwardHeaders.set("Referer", reqUrl.searchParams.get("referer") || "https://tv.cctv.com/");

    const rangeHeader = request.headers.get("Range");
    if (rangeHeader) {
      forwardHeaders.set("Range", rangeHeader);
    }

    const upstreamResp = await fetch(targetUrl.toString(), {
      method: request.method,
      headers: forwardHeaders,
      redirect: "follow",
    });

    if (!upstreamResp.ok) {
      return new Response(`Upstream error: ${upstreamResp.status}`, {
        status: upstreamResp.status,
      });
    }

    const finalUrl = upstreamResp.url || targetUrl.toString();
    const contentType = upstreamResp.headers.get("Content-Type") || "";
    const isM3u8 =
      contentType.includes("mpegurl") ||
      contentType.includes("x-mpegURL") ||
      finalUrl.split("?")[0].endsWith(".m3u8");

    if (isM3u8) {
      const playlistText = await upstreamResp.text();
      const workerBase = `${reqUrl.origin}${reqUrl.pathname}`;
      const rewrittenText = rewriteM3u8(playlistText, finalUrl, workerBase, token);

      return new Response(rewrittenText, {
        status: 200,
        headers: {
          "Content-Type": "application/vnd.apple.mpegurl; charset=utf-8",
          "Access-Control-Allow-Origin": "*",
          "Cache-Control": "no-store",
        },
      });
    }

    const respHeaders = new Headers(upstreamResp.headers);
    respHeaders.set("Access-Control-Allow-Origin", "*");

    return new Response(upstreamResp.body, {
      status: upstreamResp.status,
      headers: respHeaders,
    });
  },
};

function rewriteM3u8(content, baseUrl, workerBase, token) {
  const buildProxyUrl = (rawUri) => {
    try {
      const resolved = new URL(rawUri, baseUrl).toString();
      const params = new URLSearchParams();
      if (token) params.set("token", token);
      params.set("url", resolved);
      return `${workerBase}?${params.toString()}`;
    } catch {
      return rawUri;
    }
  };

  return content
    .split(/\r?\n/)
    .map((line) => {
      const trimmed = line.trim();
      if (!trimmed) return line;
      if (trimmed.startsWith("#")) {
        return line.replace(/URI="([^"]+)"/g, (_, uri) => {
          return `URI="${buildProxyUrl(uri)}"`;
        });
      }
      return buildProxyUrl(trimmed);
    })
    .join("\n");
}
