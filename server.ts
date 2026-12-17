import http from 'node:http';
import path from 'node:path';
import fs from 'node:fs';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const rawEnvPort = Number(process.env.PORT);
const port = Number(
  process.env.DEFAULT_APP_PORT ||
    (Number.isFinite(rawEnvPort) && rawEnvPort > 0 && rawEnvPort !== 8080 ? rawEnvPort : 3000)
);
const PLUGIN_VERSION = 56;

interface CacheEntry<T> {
  expiresAt: number;
  data: T;
}

const skipsCache = new Map<string, CacheEntry<unknown>>();
const subsCache = new Map<string, CacheEntry<unknown>>();
const crashUploadRateMap = new Map<string, number[]>();
const CRASH_LOGS_DIR = path.resolve(__dirname, 'crash_logs');
const MAX_CRASH_BODY_BYTES = 128 * 1024;
const MAX_STORED_CRASH_FILES = 50;

function redactSensitiveText(input: string): string {
  return input
    .replace(/(api_token|token|passkey|password|pass|key)=([^&\s"']+)/gi, '$1=[REDACTED]')
    .replace(/(Bearer\s+)([A-Za-z0-9._\-+/=]+)/gi, '$1[REDACTED]')
    .replace(/(\/announce\/)([0-9a-f]{16,})/gi, '$1[REDACTED]')
    .replace(/(\/torrents\/download\/\d+\.)([0-9a-f]{16,})/gi, '$1[REDACTED]');
}

function getClientIp(req: http.IncomingMessage): string {
  const fwd = req.headers['x-forwarded-for'];
  const first = Array.isArray(fwd) ? fwd[0] : fwd;
  if (first) return first.split(',')[0].trim();
  return req.socket.remoteAddress || 'unknown';
}

function isCrashUploadRateLimited(ip: string): boolean {
  const now = Date.now();
  const windowMs = 10 * 60_000;
  const recent = (crashUploadRateMap.get(ip) || []).filter((ts) => now - ts < windowMs);
  if (recent.length >= 20) {
    crashUploadRateMap.set(ip, recent);
    return true;
  }
  recent.push(now);
  crashUploadRateMap.set(ip, recent);
  if (crashUploadRateMap.size > 500) {
    const oldestKey = crashUploadRateMap.keys().next().value;
    if (oldestKey !== undefined) crashUploadRateMap.delete(oldestKey);
  }
  return false;
}

function pruneCrashLogsDir(): void {
  try {
    if (!fs.existsSync(CRASH_LOGS_DIR)) return;
    const files = fs
      .readdirSync(CRASH_LOGS_DIR)
      .filter((f) => f.endsWith('.json'))
      .map((f) => {
        const full = path.resolve(CRASH_LOGS_DIR, f);
        const mtime = fs.existsSync(full) ? fs.statSync(full).mtimeMs : 0;
        return { full, mtime };
      })
      .sort((a, b) => b.mtime - a.mtime);
    for (let i = MAX_STORED_CRASH_FILES; i < files.length; i++) {
      const target = files[i].full;
      if (target.startsWith(CRASH_LOGS_DIR + path.sep)) {
        fs.unlinkSync(target);
      }
    }
  } catch {
    // Ignore pruning errors
  }
}

function getCached<T>(map: Map<string, CacheEntry<T>>, key: string): T | null {
  const hit = map.get(key);
  if (!hit) return null;
  if (Date.now() > hit.expiresAt) {
    map.delete(key);
    return null;
  }
  return hit.data;
}

function setCached<T>(map: Map<string, CacheEntry<T>>, key: string, data: T, ttlMs: number): void {
  if (map.size > 200) {
    const firstKey = map.keys().next().value;
    if (firstKey !== undefined) map.delete(firstKey);
  }
  map.set(key, { expiresAt: Date.now() + ttlMs, data });
}

function getBaseUrl(req: http.IncomingMessage): string {
  if (process.env.APP_URL && process.env.APP_URL !== 'MY_APP_URL') {
    return process.env.APP_URL.replace(/\/$/, '');
  }
  const forwardedHost = req.headers['x-forwarded-host'];
  const host = (Array.isArray(forwardedHost) ? forwardedHost[0] : forwardedHost) || req.headers.host || `localhost:${port}`;
  const forwardedProto = req.headers['x-forwarded-proto'];
  const proto = (Array.isArray(forwardedProto) ? forwardedProto[0] : forwardedProto) || 'https';
  return `${proto}://${host}`;
}

function sendJson(res: http.ServerResponse, statusCode: number, payload: unknown): void {
  const body = JSON.stringify(payload, null, 2);
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Methods': 'GET, POST, HEAD, OPTIONS',
    'Access-Control-Allow-Headers': 'Origin, X-Requested-With, Content-Type, Accept, Range, Authorization'
  });
  res.end(body);
}

function serveFileWithRange(
  req: http.IncomingMessage,
  res: http.ServerResponse,
  filePath: string,
  contentType: string,
  extraHeaders: Record<string, string> = {}
): void {
  if (!fs.existsSync(filePath)) {
    sendJson(res, 404, { error: 'Asset not found' });
    return;
  }

  const stat = fs.statSync(filePath);
  const totalSize = stat.size;
  const rangeHeader = req.headers.range;

  const baseHeaders: Record<string, string> = {
    'Content-Type': contentType,
    'Accept-Ranges': 'bytes',
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Methods': 'GET, HEAD, OPTIONS',
    'Access-Control-Allow-Headers': 'Range, If-Range, Content-Type, Origin, Accept',
    'Access-Control-Expose-Headers': 'Content-Length, Content-Range, Accept-Ranges',
    ...extraHeaders
  };

  if (rangeHeader && rangeHeader.startsWith('bytes=')) {
    const spec = rangeHeader.replace('bytes=', '').trim();
    const [startRaw, endRaw] = spec.split('-');
    let start = startRaw ? Number.parseInt(startRaw, 10) : 0;
    let end = endRaw ? Number.parseInt(endRaw, 10) : totalSize - 1;

    if (!startRaw && endRaw) {
      const suffixLen = Number.parseInt(endRaw, 10);
      start = Math.max(0, totalSize - suffixLen);
      end = totalSize - 1;
    }

    if (Number.isNaN(start) || Number.isNaN(end) || start < 0 || start >= totalSize || end < start) {
      res.writeHead(416, {
        ...baseHeaders,
        'Content-Range': `bytes */${totalSize}`
      });
      res.end();
      return;
    }

    end = Math.min(end, totalSize - 1);
    const chunkSize = end - start + 1;

    res.writeHead(206, {
      ...baseHeaders,
      'Content-Range': `bytes ${start}-${end}/${totalSize}`,
      'Content-Length': String(chunkSize)
    });

    if (req.method === 'HEAD') {
      res.end();
      return;
    }
    fs.createReadStream(filePath, { start, end }).pipe(res);
    return;
  }

  res.writeHead(200, {
    ...baseHeaders,
    'Content-Length': String(totalSize)
  });

  if (req.method === 'HEAD') {
    res.end();
    return;
  }
  fs.createReadStream(filePath).pipe(res);
}

async function fetchJsonSafe(url: string, timeoutMs = 4500): Promise<unknown | null> {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const resp = await fetch(url, {
      signal: controller.signal,
      headers: {
        Accept: 'application/json',
        'User-Agent': 'North-Proxy-API/27'
      }
    });
    if (!resp.ok) return null;
    const text = (await resp.text()).trim();
    if (!text.startsWith('{') && !text.startsWith('[')) return null;
    return JSON.parse(text);
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
  }
}

const server = http.createServer(async (req, res) => {
  res.setHeader('Access-Control-Allow-Origin', '*');
  res.setHeader('Access-Control-Allow-Methods', 'GET, POST, HEAD, OPTIONS');
  res.setHeader('Access-Control-Allow-Headers', 'Origin, X-Requested-With, Content-Type, Accept, Range, Authorization');
  res.setHeader('Access-Control-Expose-Headers', 'Content-Length, Content-Range, Accept-Ranges');

  if (req.method === 'OPTIONS') {
    res.writeHead(204);
    res.end();
    return;
  }

  const rawUrl = req.url || '/';
  const parsedUrl = new URL(rawUrl, `http://localhost:${port}`);
  const pathname = parsedUrl.pathname;

  // 1. Proxy API Health & Discovery
  if ((req.method === 'GET' || req.method === 'HEAD') && (pathname === '/api/health' || pathname === '/api')) {
    const baseUrl = getBaseUrl(req);
    const introExists = fs.existsSync(path.join(__dirname, 'public', 'north_intro.mp4'));
    sendJson(res, 200, {
      ok: true,
      service: 'north-proxy-api',
      version: PLUGIN_VERSION,
      introAvailable: introExists,
      endpoints: {
        health: `${baseUrl}/api/health`,
        introVideo: `${baseUrl}/api/intro.mp4`,
        skips: `${baseUrl}/api/skips`,
        subtitles: `${baseUrl}/api/subtitles`,
        torrent: `${baseUrl}/api/torrent`,
        proxy: `${baseUrl}/api/proxy`,
        crashLog: `${baseUrl}/api/crash-log`,
        crashLogs: `${baseUrl}/api/crash-logs`,
        plugins: `${baseUrl}/plugins.json`,
        repo: `${baseUrl}/repo.json`
      }
    });
    return;
  }

  // 1B. Automatic Crash & Debug Log Ingestion (POST /api/crash-log) and Recent Listing (GET /api/crash-logs)
  if (req.method === 'POST' && pathname === '/api/crash-log') {
    const clientIp = getClientIp(req);
    if (isCrashUploadRateLimited(clientIp)) {
      sendJson(res, 429, { ok: false, error: 'Too many crash reports from this client' });
      return;
    }

    let totalBytes = 0;
    const chunks: Buffer[] = [];
    let aborted = false;

    req.on('data', (chunk: Buffer) => {
      if (aborted) return;
      totalBytes += chunk.length;
      if (totalBytes > MAX_CRASH_BODY_BYTES) {
        aborted = true;
        sendJson(res, 413, { ok: false, error: 'Crash report exceeds 128 KB limit' });
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });

    req.on('end', () => {
      if (aborted) return;
      try {
        const rawText = Buffer.concat(chunks).toString('utf-8').trim();
        if (!rawText.startsWith('{')) {
          sendJson(res, 400, { ok: false, error: 'Expected JSON object payload' });
          return;
        }
        const parsed = JSON.parse(rawText) as Record<string, unknown>;
        const sanitizedLogs = Array.isArray(parsed.recentLogs)
          ? parsed.recentLogs.slice(-200).map((line) => redactSensitiveText(String(line ?? '')).slice(0, 1000))
          : [];

        const rawPlayerState = (parsed.playerState && typeof parsed.playerState === 'object')
          ? (parsed.playerState as Record<string, unknown>)
          : {};

        const reportId = `crash_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`;
        const sanitizedReport = {
          id: reportId,
          receivedAtUtc: new Date().toISOString(),
          pluginVersion: Number(parsed.pluginVersion) || PLUGIN_VERSION,
          reportType: redactSensitiveText(String(parsed.reportType || 'unknown')).slice(0, 48),
          timestampUtc: redactSensitiveText(String(parsed.timestampUtc || '')).slice(0, 48),
          device: redactSensitiveText(String(parsed.device || '')).slice(0, 120),
          androidRelease: redactSensitiveText(String(parsed.androidRelease || '')).slice(0, 32),
          androidSdk: Number(parsed.androidSdk) || 0,
          threadName: redactSensitiveText(String(parsed.threadName || '')).slice(0, 80),
          summary: redactSensitiveText(String(parsed.summary || '')).slice(0, 400),
          exceptionClass: redactSensitiveText(String(parsed.exceptionClass || '')).slice(0, 160),
          exceptionMessage: redactSensitiveText(String(parsed.exceptionMessage || '')).slice(0, 400),
          stackTrace: redactSensitiveText(String(parsed.stackTrace || '')).slice(0, 6000),
          playerState: {
            stateSummary: redactSensitiveText(String(rawPlayerState.stateSummary || '')).slice(0, 240),
            lastValidPositionMs: Number(rawPlayerState.lastValidPositionMs) || 0,
            lastKnownDurationMs: Number(rawPlayerState.lastKnownDurationMs) || 0,
            lastRequestedSeekMs: Number(rawPlayerState.lastRequestedSeekMs) || -1,
            activeHashPrefix: redactSensitiveText(String(rawPlayerState.activeHashPrefix || '')).slice(0, 16)
          },
          recentLogs: sanitizedLogs
        };

        fs.mkdirSync(CRASH_LOGS_DIR, { recursive: true });
        const safeFileName = `${reportId.replace(/[^a-zA-Z0-9_-]/g, '')}.json`;
        const resolvedPath = path.resolve(CRASH_LOGS_DIR, safeFileName);
        if (!resolvedPath.startsWith(CRASH_LOGS_DIR + path.sep)) {
          sendJson(res, 400, { ok: false, error: 'Invalid report filename' });
          return;
        }
        fs.writeFileSync(resolvedPath, JSON.stringify(sanitizedReport, null, 2), 'utf-8');
        pruneCrashLogsDir();

        console.error(
          `[North CrashLog] ${sanitizedReport.reportType} v${sanitizedReport.pluginVersion} | ${sanitizedReport.summary}`
        );
        sendJson(res, 200, { ok: true, id: reportId });
      } catch {
        sendJson(res, 400, { ok: false, error: 'Invalid JSON payload' });
      }
    });
    return;
  }

  if (req.method === 'GET' && pathname === '/api/crash-logs') {
    try {
      const limit = Math.min(25, Math.max(1, Number(parsedUrl.searchParams.get('limit') || '10')));
      if (!fs.existsSync(CRASH_LOGS_DIR)) {
        sendJson(res, 200, { ok: true, count: 0, reports: [] });
        return;
      }
      const files = fs
        .readdirSync(CRASH_LOGS_DIR)
        .filter((f) => f.endsWith('.json'))
        .map((f) => {
          const full = path.resolve(CRASH_LOGS_DIR, f);
          const mtime = fs.existsSync(full) ? fs.statSync(full).mtimeMs : 0;
          return { full, mtime };
        })
        .sort((a, b) => b.mtime - a.mtime)
        .slice(0, limit);

      const reports = files
        .filter((entry) => entry.full.startsWith(CRASH_LOGS_DIR + path.sep))
        .map((entry) => {
          try {
            return JSON.parse(fs.readFileSync(entry.full, 'utf-8'));
          } catch {
            return null;
          }
        })
        .filter(Boolean);

      sendJson(res, 200, { ok: true, count: reports.length, reports });
    } catch {
      sendJson(res, 500, { ok: false, error: 'Failed reading crash logs' });
    }
    return;
  }

  // 2. Studio Intro Video & Hero Photography Routes (Range-capable MP4)
  if ((req.method === 'GET' || req.method === 'HEAD') && (pathname === '/api/intro.mp4' || pathname === '/north_intro.mp4')) {
    const introPath = path.join(__dirname, 'public', 'north_intro.mp4');
    serveFileWithRange(req, res, introPath, 'video/mp4', {
      'Cache-Control': 'public, max-age=86400',
      'Content-Disposition': 'inline; filename="north_intro.mp4"'
    });
    return;
  }

  if ((req.method === 'GET' || req.method === 'HEAD') && pathname === '/north_hero.jpg') {
    const heroPath = path.join(__dirname, 'public', 'north_hero.jpg');
    serveFileWithRange(req, res, heroPath, 'image/jpeg', {
      'Cache-Control': 'public, max-age=86400'
    });
    return;
  }

  // 3. Aggregated Skip Intro / Recap / Outro API (TheIntroDB + IntroDB)
  if (req.method === 'GET' && pathname === '/api/skips') {
    const tmdbId = (parsedUrl.searchParams.get('tmdb_id') || '').trim();
    const rawImdbId = (parsedUrl.searchParams.get('imdb_id') || '').trim();
    const imdbId = rawImdbId
      ? (rawImdbId.startsWith('tt') ? rawImdbId : `tt${rawImdbId.padStart(7, '0')}`)
      : '';
    const season = (parsedUrl.searchParams.get('season') || '').trim();
    const episode = (parsedUrl.searchParams.get('episode') || '').trim();
    const isMovie = parsedUrl.searchParams.get('type') === 'movie' || (!season && !episode);

    if (!tmdbId && !imdbId) {
      sendJson(res, 400, { error: 'Missing tmdb_id or imdb_id' });
      return;
    }

    const cacheKey = `${tmdbId}|${imdbId}|${season}|${episode}|${isMovie}`;
    const cached = getCached(skipsCache, cacheKey);
    if (cached) {
      sendJson(res, 200, cached);
      return;
    }

    const theIntroUrls: string[] = [];
    if (tmdbId) {
      theIntroUrls.push(
        isMovie
          ? `https://api.theintrodb.org/v4/media?tmdb_id=${encodeURIComponent(tmdbId)}`
          : `https://api.theintrodb.org/v4/media?tmdb_id=${encodeURIComponent(tmdbId)}&season=${encodeURIComponent(season)}&episode=${encodeURIComponent(episode)}`
      );
    }
    if (imdbId) {
      theIntroUrls.push(
        isMovie
          ? `https://api.theintrodb.org/v4/media?imdb_id=${encodeURIComponent(imdbId)}`
          : `https://api.theintrodb.org/v4/media?imdb_id=${encodeURIComponent(imdbId)}&season=${encodeURIComponent(season)}&episode=${encodeURIComponent(episode)}`
      );
    }

    const introDbUrl = !isMovie && imdbId && season && episode
      ? `https://api.introdb.app/segments?imdb_id=${encodeURIComponent(imdbId)}&season=${encodeURIComponent(season)}&episode=${encodeURIComponent(episode)}`
      : null;

    const [theIntroFirst, introDbData] = await Promise.all([
      (async () => {
        for (const u of theIntroUrls) {
          const data = await fetchJsonSafe(u, 3500);
          if (data) return data;
        }
        return null;
      })(),
      introDbUrl ? fetchJsonSafe(introDbUrl, 3500) : Promise.resolve(null)
    ]);

    const payload = {
      ok: true,
      theIntroDb: theIntroFirst,
      introDb: introDbData
    };
    setCached(skipsCache, cacheKey, payload, 10 * 60_000);
    sendJson(res, 200, payload);
    return;
  }

  // 4. Subtitle Lookup & CORS Subtitle Proxy API
  if ((req.method === 'GET' || req.method === 'HEAD') && pathname === '/api/subtitles') {
    const rawSubUrl = (parsedUrl.searchParams.get('url') || '').trim();
    if (rawSubUrl.startsWith('http://') || rawSubUrl.startsWith('https://')) {
      try {
        const upstream = await fetch(rawSubUrl, {
          headers: { 'User-Agent': 'North-Proxy-API/27' }
        });
        if (!upstream.ok) {
          sendJson(res, 502, { error: `Upstream subtitle HTTP ${upstream.status}` });
          return;
        }
        const buf = Buffer.from(await upstream.arrayBuffer());
        const contentType = rawSubUrl.toLowerCase().endsWith('.vtt')
          ? 'text/vtt; charset=utf-8'
          : 'application/x-subrip; charset=utf-8';
        res.writeHead(200, {
          'Content-Type': contentType,
          'Content-Length': String(buf.length),
          'Access-Control-Allow-Origin': '*'
        });
        res.end(req.method === 'HEAD' ? undefined : buf);
      } catch (err) {
        sendJson(res, 502, { error: String(err) });
      }
      return;
    }

    const rawImdbId = (parsedUrl.searchParams.get('imdb_id') || '').trim();
    const imdbId = rawImdbId
      ? (rawImdbId.startsWith('tt') ? rawImdbId : `tt${rawImdbId.padStart(7, '0')}`)
      : '';
    const season = (parsedUrl.searchParams.get('season') || '').trim();
    const episode = (parsedUrl.searchParams.get('episode') || '').trim();
    if (!imdbId) {
      sendJson(res, 400, { error: 'Missing url or imdb_id' });
      return;
    }

    const cacheKey = `${imdbId}|${season}|${episode}`;
    const cached = getCached(subsCache, cacheKey);
    if (cached) {
      sendJson(res, 200, cached);
      return;
    }

    const stremioUrl = season && episode
      ? `https://opensubtitles-v3.strem.io/subtitles/series/${encodeURIComponent(imdbId)}:${encodeURIComponent(season)}:${encodeURIComponent(episode)}.json`
      : `https://opensubtitles-v3.strem.io/subtitles/movie/${encodeURIComponent(imdbId)}.json`;

    const data = await fetchJsonSafe(stremioUrl, 5000);
    if (!data) {
      sendJson(res, 502, { error: 'Failed to reach subtitle provider' });
      return;
    }
    setCached(subsCache, cacheKey, data, 15 * 60_000);
    sendJson(res, 200, data);
    return;
  }

  // 5. Authenticated .torrent Fetch Proxy
  if (req.method === 'GET' && pathname === '/api/torrent') {
    const targetUrl = (parsedUrl.searchParams.get('url') || '').trim();
    const token = (parsedUrl.searchParams.get('token') || '').trim();
    if (!targetUrl.startsWith('http://') && !targetUrl.startsWith('https://')) {
      sendJson(res, 400, { error: 'Invalid torrent url' });
      return;
    }

    try {
      const headers: Record<string, string> = {
        Accept: 'application/x-bittorrent, application/octet-stream, */*',
        'User-Agent': 'North-Proxy-API/27'
      };
      if (token) headers.Authorization = `Bearer ${token}`;
      const upstream = await fetch(targetUrl, { headers });
      if (!upstream.ok) {
        sendJson(res, upstream.status, { error: `Upstream HTTP ${upstream.status}` });
        return;
      }
      const bytes = Buffer.from(await upstream.arrayBuffer());
      res.writeHead(200, {
        'Content-Type': 'application/x-bittorrent',
        'Content-Length': String(bytes.length),
        'Access-Control-Allow-Origin': '*'
      });
      res.end(bytes);
    } catch (err) {
      sendJson(res, 502, { error: String(err) });
    }
    return;
  }

  // 6. Streaming HTTP/HTTPS Range Proxy
  if ((req.method === 'GET' || req.method === 'HEAD') && pathname === '/api/proxy') {
    const targetUrl = (parsedUrl.searchParams.get('url') || '').trim();
    if (!targetUrl.startsWith('http://') && !targetUrl.startsWith('https://')) {
      sendJson(res, 400, { error: 'Invalid proxy target url' });
      return;
    }

    try {
      const fwdHeaders: Record<string, string> = {
        'User-Agent': 'North-Proxy-API/27'
      };
      if (req.headers.range) {
        fwdHeaders.Range = String(req.headers.range);
      }
      const upstream = await fetch(targetUrl, {
        method: req.method,
        headers: fwdHeaders
      });

      const outHeaders: Record<string, string> = {
        'Content-Type': upstream.headers.get('content-type') || 'application/octet-stream',
        'Accept-Ranges': upstream.headers.get('accept-ranges') || 'bytes',
        'Access-Control-Allow-Origin': '*',
        'Access-Control-Expose-Headers': 'Content-Length, Content-Range, Accept-Ranges'
      };
      const cl = upstream.headers.get('content-length');
      if (cl) outHeaders['Content-Length'] = cl;
      const cr = upstream.headers.get('content-range');
      if (cr) outHeaders['Content-Range'] = cr;

      res.writeHead(upstream.status, outHeaders);
      if (req.method === 'HEAD' || !upstream.body) {
        res.end();
        return;
      }
      const reader = upstream.body.getReader();
      try {
        while (true) {
          const { done, value } = await reader.read();
          if (done) break;
          if (value) res.write(Buffer.from(value));
        }
      } finally {
        reader.releaseLock();
        res.end();
      }
    } catch (err) {
      if (!res.headersSent) {
        sendJson(res, 502, { error: String(err) });
      } else {
        res.end();
      }
    }
    return;
  }

  // 7. Cloudstream Repository & Plugin Manifest Routes
  if (req.method === 'GET' && pathname === '/repo.json') {
    const baseUrl = getBaseUrl(req);
    sendJson(res, 200, {
      name: 'North',
      description:
        'Nordic and Danish movies and series extension for CloudStream 3 (by sealinwater). Requires a NordicBytes account and UNIT3D API key. Apply at https://nordicbytes.org/application, then copy your API token from Profile -> Settings -> API Key into North settings.',
      iconUrl: 'https://raw.githubusercontent.com/sealinwater/north/builds/icon.png',
      manifestVersion: 1,
      pluginLists: [`${baseUrl}/plugins.json`]
    });
    return;
  }

  if (req.method === 'GET' && pathname === '/plugins.json') {
    const baseUrl = getBaseUrl(req);
    const cs3Path = fs.existsSync(path.join(__dirname, 'North.cs3'))
      ? path.join(__dirname, 'North.cs3')
      : path.join(__dirname, 'NordicBytesPlugin.cs3');
    let fileSize = 326000;
    if (fs.existsSync(cs3Path)) {
      fileSize = fs.statSync(cs3Path).size;
    }

    sendJson(res, 200, [
      {
        url: `${baseUrl}/North.cs3`,
        status: 1,
        version: PLUGIN_VERSION,
        name: 'North',
        internalName: 'North',
        authors: ['sealinwater'],
        description:
          'Nordic and Danish movies and series for CloudStream via NordicBytes. Requires a NordicBytes account and UNIT3D API key (apply at nordicbytes.org/application, then copy your token from Profile -> Settings -> API Key into North settings). Supports seekable MKV/MP4 streaming, Chromecast stereo audio, intro skipping, and Stealth Ghost Proxy.',
        iconUrl: 'https://raw.githubusercontent.com/sealinwater/north/builds/icon.png',
        fileSize: fileSize,
        apiVersion: 1
      }
    ]);
    return;
  }

  if (
    req.method === 'GET' &&
    (pathname === '/North.cs3' || pathname === '/NordicBytesPlugin.cs3' || pathname === '/NordicBytes.cs3')
  ) {
    const filePath = fs.existsSync(path.join(__dirname, 'North.cs3'))
      ? path.join(__dirname, 'North.cs3')
      : path.join(__dirname, 'NordicBytesPlugin.cs3');
    if (fs.existsSync(filePath)) {
      const stat = fs.statSync(filePath);
      res.writeHead(200, {
        'Content-Type': 'application/octet-stream',
        'Content-Length': String(stat.size),
        'Content-Disposition': 'attachment; filename="North.cs3"'
      });
      fs.createReadStream(filePath).pipe(res);
    } else {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Plugin file not found. Please build using ./gradlew make.');
    }
    return;
  }

  if (req.method === 'POST' && pathname === '/api/claim-pymd') {
    let rawBody = '';
    req.on('data', (chunk) => {
      rawBody += chunk;
    });
    req.on('end', async () => {
      try {
        const parsed = rawBody ? JSON.parse(rawBody) : {};
        const apiKey = String(parsed?.apiKey || '').trim();
        const customSlug = String(parsed?.customSlug || 'north').trim();
        if (!apiKey) {
          sendJson(res, 400, { error: 'Please enter your py.md API Key from py.md/settings' });
          return;
        }
        const response = await fetch('https://py.md/api/links', {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            'X-API-KEY': apiKey
          },
          body: JSON.stringify({
            target: 'https://raw.githubusercontent.com/sealinwater/north/builds/repo.json',
            domain: 'py.md',
            customurl: customSlug,
            description: 'North Cloudstream Repository'
          })
        });
        const data = await response.json();
        sendJson(res, response.status, data);
      } catch (err) {
        sendJson(res, 500, { error: String(err) });
      }
    });
    return;
  }

  const baseUrl = getBaseUrl(req);
  const githubRepoUrl = 'https://raw.githubusercontent.com/sealinwater/north/builds/repo.json';
  const pyMdNorthUrl = 'https://py.md/north';
  const pyMdAutoUrl = 'https://py.md/pwahR';
  const cs3Url = 'https://raw.githubusercontent.com/sealinwater/north/builds/North.cs3';
  const cloudstreamProtocolUrl = 'cloudstreamrepo://raw.githubusercontent.com/sealinwater/north/builds/repo.json';
  const qrCodeUrl = `https://api.qrserver.com/v1/create-qr-code/?size=220x220&data=${encodeURIComponent(cloudstreamProtocolUrl)}`;

  const html = `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0">
  <title>North · CloudStream Extension</title>
  <meta name="description" content="Nordic and Danish movies and series extension for CloudStream 3.">
  <script src="https://cdn.tailwindcss.com"></script>
  <link rel="preconnect" href="https://fonts.googleapis.com">
  <link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
  <link href="https://fonts.googleapis.com/css2?family=DM+Sans:wght@400;500;600&family=JetBrains+Mono:wght@400;500&family=Plus+Jakarta+Sans:wght@500;600;700&display=swap" rel="stylesheet">
  <style>
    body {
      font-family: 'DM Sans', -apple-system, BlinkMacSystemFont, sans-serif;
      background-color: #070A0F;
      color: #E2E8F0;
      -webkit-font-smoothing: antialiased;
    }
    h1, h2, h3, .font-display {
      font-family: 'Plus Jakarta Sans', -apple-system, BlinkMacSystemFont, sans-serif;
      text-wrap: balance;
    }
    code, pre, .font-mono {
      font-family: 'JetBrains Mono', ui-monospace, monospace;
      font-variant-numeric: tabular-nums;
    }
  </style>
</head>
<body class="bg-[#070A0F] text-slate-200 min-h-screen">
  <header class="border-b border-slate-800/80 bg-[#070A0F]/95 sticky top-0 z-30 backdrop-blur-sm">
    <div class="max-w-6xl mx-auto px-6 h-16 flex items-center justify-between gap-8">
      <a href="/" class="font-display text-lg font-semibold tracking-tight text-white whitespace-nowrap shrink-0">
        North
      </a>
      <nav class="hidden md:flex items-center gap-7 text-sm text-slate-400">
        <a href="#intro" class="hover:text-white transition-colors whitespace-nowrap shrink-0">Intro</a>
        <a href="#setup" class="hover:text-white transition-colors whitespace-nowrap shrink-0">Account Setup</a>
        <a href="#install" class="hover:text-white transition-colors whitespace-nowrap shrink-0">Install</a>
        <a href="#endpoints" class="hover:text-white transition-colors whitespace-nowrap shrink-0">Endpoints</a>
      </nav>
      <div class="shrink-0">
        <a href="${cloudstreamProtocolUrl}" class="inline-flex items-center px-4 py-2 text-xs font-medium text-white bg-sky-600 hover:bg-sky-500 rounded-md transition-colors whitespace-nowrap shrink-0">
          Install in CloudStream
        </a>
      </div>
    </div>
  </header>

  <main class="max-w-6xl mx-auto px-6">
    <!-- Hero -->
    <section class="py-14 lg:py-20 grid grid-cols-1 lg:grid-cols-12 gap-10 lg:gap-12 items-stretch border-b border-slate-800/80">
      <div class="lg:col-span-6 flex flex-col justify-center">
        <div class="flex items-center gap-2 text-xs text-slate-400 mb-5 font-mono">
          <span>Version ${PLUGIN_VERSION}</span>
          <span aria-hidden="true">·</span>
          <span>CloudStream 3</span>
          <span aria-hidden="true">·</span>
          <span>sealinwater/north</span>
        </div>
        <h1 class="text-4xl sm:text-5xl font-semibold text-white tracking-tight leading-[1.08]">
          Nordic cinema in CloudStream.
        </h1>
        <p class="mt-5 text-base text-slate-300 leading-relaxed max-w-xl">
          Direct MKV and MP4 playback from NordicBytes with full timeline seeking, Chromecast stereo AAC downmixing, intro and credits skipping, automatic subtitles, and Stealth Ghost Proxy.
        </p>
        <div class="mt-8 flex flex-wrap items-center gap-4">
          <a href="${cloudstreamProtocolUrl}" class="inline-flex items-center px-5 py-2.5 text-sm font-medium text-white bg-sky-600 hover:bg-sky-500 rounded-md transition-colors whitespace-nowrap shrink-0">
            Install in CloudStream
          </a>
          <a href="${cs3Url}" class="inline-flex items-center px-4 py-2.5 text-sm font-medium text-slate-200 border border-slate-700 hover:border-slate-500 hover:text-white rounded-md transition-colors whitespace-nowrap shrink-0">
            Download North.cs3
          </a>
        </div>
        <div class="mt-8 pt-6 border-t border-slate-800/80 grid grid-cols-3 gap-6 text-xs">
          <div>
            <div class="font-mono text-slate-100 text-sm">0 B</div>
            <div class="text-slate-400 mt-0.5">Reported download</div>
          </div>
          <div>
            <div class="font-mono text-slate-100 text-sm">MKV / MP4</div>
            <div class="text-slate-400 mt-0.5">Seekable streaming</div>
          </div>
          <div>
            <div class="font-mono text-slate-100 text-sm">48 kHz AAC</div>
            <div class="text-slate-400 mt-0.5">Chromecast downmix</div>
          </div>
        </div>
      </div>

      <div class="lg:col-span-6">
        <div class="relative w-full h-full min-h-[280px] rounded-lg overflow-hidden border border-slate-800 bg-[#0D131F]">
          <img src="/north_hero.jpg" alt="Scandinavian coastal screening room overlooking a midnight fjord" referrerpolicy="no-referrer" class="w-full h-full object-cover" />
          <div class="absolute inset-0 bg-gradient-to-t from-[#070A0F]/80 via-transparent to-transparent"></div>
        </div>
      </div>
    </section>

    <!-- Studio Intro Preview -->
    <section id="intro" class="py-16 border-b border-slate-800/80">
      <div class="grid grid-cols-1 lg:grid-cols-12 gap-10 items-center">
        <div class="lg:col-span-4 space-y-3">
          <div class="text-xs font-mono text-slate-400">Studio Ident · 6.2s</div>
          <h2 class="text-2xl sm:text-3xl font-semibold text-white tracking-tight">
            Version ${PLUGIN_VERSION} opening sequence
          </h2>
          <p class="text-sm text-slate-400 leading-relaxed">
            Pre-cached locally on the device so playback begins cleanly without buffering. Includes a 48 kHz stereo theatrical mix and can be toggled off anytime in North settings.
          </p>
        </div>
        <div class="lg:col-span-8">
          <div class="rounded-lg overflow-hidden border border-slate-800 bg-black">
            <video controls playsinline preload="metadata" class="w-full aspect-video block bg-black" src="/north_intro.mp4?v=${PLUGIN_VERSION}b"></video>
          </div>
        </div>
      </div>
    </section>

    <!-- Account Setup -->
    <section id="setup" class="py-16 border-b border-slate-800/80">
      <div class="max-w-2xl mb-10">
        <div class="text-xs font-mono text-slate-400 mb-2">Requirement</div>
        <h2 class="text-2xl sm:text-3xl font-semibold text-white tracking-tight">
          NordicBytes account and API key
        </h2>
        <p class="mt-3 text-sm text-slate-400 leading-relaxed">
          North queries the private <code class="text-slate-200">nordicbytes.org</code> UNIT3D API. You need an approved account and your personal API token before browsing or streaming.
        </p>
      </div>

      <div class="grid grid-cols-1 md:grid-cols-3 gap-8">
        <div class="border-t border-slate-800 pt-5 space-y-2.5">
          <div class="text-xs font-mono text-slate-400">01</div>
          <h3 class="text-base font-semibold text-white">Apply on NordicBytes</h3>
          <p class="text-sm text-slate-400 leading-relaxed">
            Submit an application at <a href="https://nordicbytes.org/application" target="_blank" rel="noopener noreferrer" class="text-sky-400 hover:text-sky-300 underline underline-offset-2">nordicbytes.org/application</a>. Application text is public for member vouching, so never include your real name or personal details. Attach at least 2 tracker proof screenshots (staff only).
          </p>
        </div>
        <div class="border-t border-slate-800 pt-5 space-y-2.5">
          <div class="text-xs font-mono text-slate-400">02</div>
          <h3 class="text-base font-semibold text-white">Copy your API token</h3>
          <p class="text-sm text-slate-400 leading-relaxed">
            Once approved, sign in at <a href="https://nordicbytes.org/login" target="_blank" rel="noopener noreferrer" class="text-sky-400 hover:text-sky-300 underline underline-offset-2">nordicbytes.org/login</a>, open <strong>Profile &rarr; Settings &rarr; API Key</strong>, and copy your UNIT3D token.
          </p>
        </div>
        <div class="border-t border-slate-800 pt-5 space-y-2.5">
          <div class="text-xs font-mono text-slate-400">03</div>
          <h3 class="text-base font-semibold text-white">Save in CloudStream</h3>
          <p class="text-sm text-slate-400 leading-relaxed">
            Open <strong>Settings &rarr; Extensions &rarr; North</strong>, paste your token into <strong>NordicBytes API Key</strong>, and tap <strong>Save &amp; Restart</strong>.
          </p>
        </div>
      </div>
    </section>

    <!-- Install & Repository Links -->
    <section id="install" class="py-16 border-b border-slate-800/80">
      <div class="grid grid-cols-1 lg:grid-cols-12 gap-10 items-start">
        <div class="lg:col-span-8 space-y-6">
          <div>
            <div class="text-xs font-mono text-slate-400 mb-2">Repository</div>
            <h2 class="text-2xl font-semibold text-white tracking-tight">Install in CloudStream</h2>
            <p class="text-sm text-slate-400 mt-2">
              Enter shortcode <code class="text-slate-200">!north</code> or <code class="text-slate-200">!pwahR</code> in CloudStream Extensions, or copy a repository URL below.
            </p>
          </div>

          <div class="space-y-4">
            <div>
              <label for="northInput" class="block text-xs text-slate-400 mb-1.5">Short URL (py.md)</label>
              <div class="flex gap-2">
                <input id="northInput" readonly value="${pyMdNorthUrl}" class="flex-1 bg-[#0D131F] border border-slate-800 rounded-md px-3 py-2 text-xs font-mono text-slate-200 focus:outline-none focus:border-sky-500">
                <button type="button" onclick="copyToClipboard('northInput', 'northBtn')" id="northBtn" class="px-4 py-2 text-xs font-medium text-white bg-slate-800 hover:bg-slate-700 rounded-md transition-colors whitespace-nowrap shrink-0">
                  Copy
                </button>
              </div>
            </div>

            <div>
              <label for="shortInput" class="block text-xs text-slate-400 mb-1.5">Mirror Short URL</label>
              <div class="flex gap-2">
                <input id="shortInput" readonly value="${pyMdAutoUrl}" class="flex-1 bg-[#0D131F] border border-slate-800 rounded-md px-3 py-2 text-xs font-mono text-slate-200 focus:outline-none focus:border-sky-500">
                <button type="button" onclick="copyToClipboard('shortInput', 'shortBtn')" id="shortBtn" class="px-4 py-2 text-xs font-medium text-white bg-slate-800 hover:bg-slate-700 rounded-md transition-colors whitespace-nowrap shrink-0">
                  Copy
                </button>
              </div>
            </div>

            <div>
              <label for="repoInput" class="block text-xs text-slate-400 mb-1.5">Direct GitHub Manifest</label>
              <div class="flex gap-2">
                <input id="repoInput" readonly value="${githubRepoUrl}" class="flex-1 bg-[#0D131F] border border-slate-800 rounded-md px-3 py-2 text-xs font-mono text-slate-200 focus:outline-none focus:border-sky-500">
                <button type="button" onclick="copyToClipboard('repoInput', 'repoBtn')" id="repoBtn" class="px-4 py-2 text-xs font-medium text-white bg-slate-800 hover:bg-slate-700 rounded-md transition-colors whitespace-nowrap shrink-0">
                  Copy
                </button>
              </div>
            </div>
          </div>
        </div>

        <div class="lg:col-span-4 bg-[#0D131F] border border-slate-800 rounded-lg p-6 flex flex-col items-center text-center">
          <div class="text-sm font-medium text-white mb-1">Scan to install</div>
          <p class="text-xs text-slate-400 mb-5">Open directly with CloudStream on Android</p>
          <div class="bg-white p-3 rounded-md">
            <img src="${qrCodeUrl}" alt="CloudStream repository QR code" referrerpolicy="no-referrer" class="w-40 h-40 block">
          </div>
          <div class="mt-4 text-xs font-mono text-slate-500">sealinwater/north · v${PLUGIN_VERSION}</div>
        </div>
      </div>
    </section>

    <!-- Companion Endpoints -->
    <section id="endpoints" class="py-14">
      <div class="flex flex-col sm:flex-row sm:items-end justify-between gap-4 mb-6">
        <div>
          <div class="text-xs font-mono text-slate-400 mb-1">Server</div>
          <h2 class="text-xl font-semibold text-white tracking-tight">HTTP Endpoints</h2>
        </div>
        <div class="text-xs font-mono text-slate-400 truncate max-w-md">${baseUrl}</div>
      </div>
      <div class="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-3 text-xs font-mono text-slate-300">
        <div class="bg-[#0D131F] border border-slate-800 rounded-md px-3.5 py-2.5">GET /repo.json</div>
        <div class="bg-[#0D131F] border border-slate-800 rounded-md px-3.5 py-2.5">GET /plugins.json</div>
        <div class="bg-[#0D131F] border border-slate-800 rounded-md px-3.5 py-2.5">GET /North.cs3</div>
        <div class="bg-[#0D131F] border border-slate-800 rounded-md px-3.5 py-2.5">GET /api/intro.mp4</div>
        <div class="bg-[#0D131F] border border-slate-800 rounded-md px-3.5 py-2.5">GET /api/skips</div>
        <div class="bg-[#0D131F] border border-slate-800 rounded-md px-3.5 py-2.5">GET /api/subtitles</div>
      </div>
    </section>
  </main>

  <footer class="border-t border-slate-800/80 py-8 mt-4">
    <div class="max-w-6xl mx-auto px-6 flex flex-col sm:flex-row items-center justify-between gap-4 text-xs text-slate-500">
      <div>North · sealinwater</div>
      <div class="flex items-center gap-6">
        <a href="https://github.com/sealinwater/north" target="_blank" rel="noopener noreferrer" class="hover:text-slate-300 transition-colors">GitHub</a>
        <a href="https://nordicbytes.org/application" target="_blank" rel="noopener noreferrer" class="hover:text-slate-300 transition-colors">NordicBytes</a>
        <a href="${cs3Url}" class="hover:text-slate-300 transition-colors">North.cs3</a>
      </div>
    </div>
  </footer>

  <script>
    function copyToClipboard(inputId, buttonId) {
      const el = document.getElementById(inputId);
      el.select();
      el.setSelectionRange(0, 99999);
      navigator.clipboard.writeText(el.value);
      const btn = document.getElementById(buttonId);
      const prev = btn.innerText;
      btn.innerText = 'Copied';
      setTimeout(() => { btn.innerText = prev; }, 1800);
    }
  </script>
</body>
</html>`;

  res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
  res.end(html);
});

server.listen(port, '0.0.0.0', () => {
  console.log(`North Cloudstream Repo & Proxy API server running on http://0.0.0.0:${port}`);
});
