# GhostRun Demo Dashboard

Small local demo UI for looking up GhostRun traces by booking/payment/request id and asking Ollama Cloud about the selected trace.

## Setup

```bash
cd demo-dashboard
cp .env.example .env
```

Edit `.env`:

```text
MONGO_URI=mongodb+srv://...
MONGO_DB=ghostrun
OLLAMA_API_KEY=...
OLLAMA_API_URL=https://ollama.com/api/chat
OLLAMA_MODEL=gpt-oss:120b
```

Install and run:

```bash
npm install
npm run dev
```

Open:

```text
http://localhost:4317
```

The browser only talks to this local Node server. Mongo and Ollama credentials stay server-side in `.env`.
