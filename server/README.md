# Nova AI backend (optional)

The app already searches the web, images and YouTube straight from the phone with no key. This server is for people who
want a search provider with a real API key kept off the phone.

    BRAVE_API_KEY=your-key node server/server.js     # Node 18+, no npm install needed
    PORT=8787  RATE_LIMIT=30 (requests/minute/IP)

- `GET /health`
- `POST /image/search`  `{"q":"red sports car"}` -> thumbnails, titles, sources
- `POST /web/search`    `{"q":"..."}`
- `POST /web/content`   `{"url":"https://..."}` -> readable text (https only, private addresses blocked, robots.txt respected, no redirects)

Photos are never accepted or stored. Reverse-image search is not provided: it needs a dedicated provider
(for example Google Lens/TinEye APIs) and is not faked here. Put the server behind HTTPS (Cloudflare, Fly, Render...).
The Android app is not pointed at this server yet.
