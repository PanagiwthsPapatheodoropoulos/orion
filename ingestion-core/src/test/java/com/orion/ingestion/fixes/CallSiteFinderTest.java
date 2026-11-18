package com.orion.ingestion.fixes;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class CallSiteFinderTest {

    private static void write(Path root, String rel, String content) throws Exception {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }

    @Test
    void findsTheLoopThatIssuesTheQueriesNotTheCallersOrTests(@TempDir Path root) throws Exception {
        write(root, "airflow/dags/wealthos_market_data_ingestion.py",
                "import requests\n\ndef execute_persist_market_data(**context):\n"
                        + "    url = f\"{WEALTHOS_API_URL}/api/v1/dags/wealthos_market_data_ingestion/tasks/task_persist_market_data\"\n"
                        + "    resp = requests.post(url, json={}, timeout=30)\n    return resp.json()\n");
        write(root, "fastapi/routers/dags.py",
                "from fastapi import APIRouter\nrouter = APIRouter()\n\n\n"
                        + "@router.post(\"/wealthos_market_data_ingestion/tasks/task_persist_market_data\")\n"
                        + "def run_dag01_task5(request):\n"
                        + "    ctx = request.context or {}\n"
                        + "    MarketDataIngestionDAG.task_fetch_active_universe(ctx)\n"
                        + "    summary = MarketDataIngestionDAG.task_persist_market_data(ctx)\n"
                        + "    return {\"status\": \"SUCCESS\", \"summary\": summary}\n");
        write(root, "fastapi/dags/dag_01_market_data_ingestion.py",
                "from database import SessionLocal\nfrom models.asset import Asset\n\n\n"
                        + "class MarketDataIngestionDAG:\n"
                        + "    @staticmethod\n"
                        + "    def task_fetch_active_universe(context):\n"
                        + "        db = SessionLocal()\n"
                        + "        assets = db.query(Asset).filter(Asset.is_active == True).all()\n"
                        + "        context[\"symbols\"] = [a.symbol for a in assets]\n"
                        + "        db.close()\n\n"
                        + "    @staticmethod\n"
                        + "    def task_persist_market_data(context):\n"
                        + "        db = SessionLocal()\n"
                        + "        for sym, data in context.get(\"ohlcv_data\", {}).items():\n"
                        + "            asset = db.query(Asset).filter(Asset.symbol == sym).first()\n"
                        + "            if asset:\n"
                        + "                asset.current_price = data[\"close\"]\n"
                        + "        db.commit()\n"
                        + "        db.close()\n");
        write(root, "fastapi/models/asset.py",
                "class Asset(Base):\n    __tablename__ = \"assets\"\n    id = Column(Integer, primary_key=True)\n");
        write(root, "fastapi/tests/test_dags_router.py",
                "def test_it(client):\n    client.post(\"/api/v1/dags/wealthos_market_data_ingestion/tasks/task_persist_market_data\")\n");

        List<Path> files;
        try (Stream<Path> s = Files.walk(root)) { files = s.filter(Files::isRegularFile).toList(); }
        var ix = new CallSiteFinder.CodeIndex(root, files, 300_000, 10_000_000);

        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("kind", "db");
        // exactly what an old finding holds: truncated, no FROM clause
        ev.put("signature", "DB sqlite: SELECT assets.id AS assets_id, assets.symbol AS assets_symbol, assets.name AS assets_name");
        ev.put("route", "POST /api/v1/dags/wealthos_market_data_ingestion/tasks/task_persist_market_data");
        ev.put("repeats", 47);
        ev.put("whereColumns", List.of("symbol"));

        var found = CallSiteFinder.find(ix, "N_PLUS_ONE", ev, "wealthos-api");

        assertThat(found).hasSize(2);   // the query site, then the handler: never the Airflow caller or the test
        var site = found.get(0);
        List<String> lines = Files.readAllLines(site.file());
        assertThat(root.relativize(site.file()).toString().replace('\\', '/')).isEqualTo("fastapi/dags/dag_01_market_data_ingestion.py");
        assertThat(lines.get(site.line() - 1)).contains("db.query(Asset).filter(Asset.symbol == sym)");
        assertThat(lines.get(site.loopLine() - 1)).contains("for sym, data in");
        assertThat(site.match()).isEqualTo("traced");
        assertThat(site.callPath().get(0)).startsWith("POST /api/v1/dags/");
        assertThat(site.callPath().get(site.callPath().size() - 1)).contains("task_persist_market_data()");
        assertThat(site.why()).contains("'assets' (Asset)").contains("47 identical calls");
        assertThat(root.relativize(found.get(1).file()).toString().replace('\\', '/')).isEqualTo("fastapi/routers/dags.py");
    }

    @Test
    void aDictLookupWithTheSameWordIsNotARouteHandler(@TempDir Path root) throws Exception {
        write(root, "airflow/dags/sync.py",
                "def run(entities):\n    print(f\"Extracted entities: {len(entities.get('assets', []))} assets\")\n");
        write(root, "fastapi/main.py",
                "from fastapi import FastAPI\nfrom routers import market\napp = FastAPI()\napp.include_router(market.router, prefix=\"/api/assets\")\n");
        write(root, "fastapi/routers/market.py",
                "from fastapi import APIRouter\nrouter = APIRouter()\n\n@router.get(\"\")\ndef list_assets(db):\n    return db.query(Asset).all()\n");
        List<Path> files;
        try (Stream<Path> s = Files.walk(root)) { files = s.filter(Files::isRegularFile).toList(); }
        var ix = new CallSiteFinder.CodeIndex(root, files, 300_000, 10_000_000);

        var found = CallSiteFinder.find(ix, "SLOW_ENDPOINT", Map.of("route", "GET /api/assets/"), "ai-service");

        assertThat(found).anySatisfy(m -> assertThat(m.file().getFileName().toString()).isEqualTo("market.py"));
        assertThat(found).noneSatisfy(m -> assertThat(m.file().getFileName().toString()).isEqualTo("sync.py"));
    }

    @Test
    void theIterableOfALoopHeaderIsNotInsideTheLoop() {
        List<String> py = List.of("def f(db):", "    for a in db.query(Asset).all():", "        print(a)");
        assertThat(CallSiteFinder.enclosingLoop(py, new boolean[]{true, true, true}, 1)).isZero();

        List<String> nested = List.of("def f(db, ids):", "    for i in ids:", "        db.query(Asset).get(i)");
        assertThat(CallSiteFinder.enclosingLoop(nested, new boolean[]{true, true, true}, 2)).isEqualTo(2);

        List<String> multiLineComp = List.of(
                "def f(symbols):",
                "    tasks = [",
                "        fetch(s)",
                "        for s in symbols",
                "    ]");
        assertThat(CallSiteFinder.enclosingLoop(multiLineComp, new boolean[]{true, true, true, true, true}, 2)).isEqualTo(4);

        List<String> beforeNormalLoop = List.of("def f(symbols):", "    x = fetch(1)", "    for s in symbols:", "        other(s)");
        assertThat(CallSiteFinder.enclosingLoop(beforeNormalLoop, new boolean[]{true, true, true, true}, 1)).isZero();
    }

    @Test
    void ignoresCachedDictLookupAndFindsHttpCallInsideCallerComprehension(@TempDir Path root) throws Exception {
        write(root, "fastapi/main.py",
                "from fastapi import FastAPI\nfrom routers import market\napp = FastAPI()\napp.include_router(market.router, prefix=\"/api/assets\")\n");
        write(root, "fastapi/routers/market.py",
                "import asyncio\nfrom fastapi import APIRouter\nfrom services.market_data_feed import fetch_batch_quotes\n"
                        + "from services.intelligence_engine import IntelligenceEngine\nrouter = APIRouter()\n\n"
                        + "@router.get(\"/daily-briefing\")\nasync def get_daily_briefing(active_symbols):\n"
                        + "    quotes = await fetch_batch_quotes(active_symbols)\n"
                        + "    val_tasks = [\n"
                        + "        IntelligenceEngine.fetch_valuation_models(s)\n"
                        + "        for s in active_symbols\n"
                        + "    ]\n"
                        + "    return {\"quotes\": quotes, \"vals\": await asyncio.gather(*val_tasks)}\n");
        write(root, "fastapi/services/market_data_feed.py",
                "def _get_from_cache(k):\n    return None\n\n"
                        + "async def fetch_batch_quotes(cleaned_symbols):\n"
                        + "    for sym in cleaned_symbols:\n"
                        + "        cached = _get_from_cache(sym)\n"
                        + "        if cached and cached.get(\"price\", 0) > 0:\n"
                        + "            continue\n");
        write(root, "fastapi/services/intelligence_engine.py",
                "import httpx\n\nclass IntelligenceEngine:\n    @staticmethod\n"
                        + "    async def fetch_valuation_models(symbol):\n"
                        + "        async with httpx.AsyncClient() as client:\n"
                        + "            return await client.get(f\"{BASE}/stock/recommendation\", params={\"symbol\": symbol})\n");

        List<Path> files;
        try (Stream<Path> s = Files.walk(root)) { files = s.filter(Files::isRegularFile).toList(); }
        var ix = new CallSiteFinder.CodeIndex(root, files, 300_000, 10_000_000);

        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("route", "GET /api/assets/daily-briefing");
        ev.put("kind", "http");
        ev.put("signature", "HTTP GET /api/v1/stock/recommendation");
        ev.put("repeats", 6);

        var found = CallSiteFinder.find(ix, "N_PLUS_ONE", ev, "wealthos-api");

        assertThat(found).noneSatisfy(m -> assertThat(m.file().getFileName().toString()).isEqualTo("market_data_feed.py"));
        assertThat(found).anySatisfy(m -> {
            assertThat(m.file().getFileName().toString()).isEqualTo("intelligence_engine.py");
            assertThat(m.match()).isEqualTo("traced");
            assertThat(m.why()).contains("market.py");
            assertThat(m.callPath()).anyMatch(step -> step.contains("get_daily_briefing()"));
            assertThat(m.callPath()).anyMatch(step -> step.contains("fetch_valuation_models()"));
        });
    }
}
