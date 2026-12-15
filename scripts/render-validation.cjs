const assert = require('node:assert/strict');
const path = require('node:path');
const fs = require('node:fs');
const { pathToFileURL } = require('node:url');

async function main() {
    const [modulePath, executablePath, output, dashboard, snapshotDashboard, expectedPath] = process.argv.slice(2);
    const { chromium } = require(modulePath);
    const browser = await chromium.launch({ executablePath, headless: true,
        args: ['--disable-background-networking', '--disable-component-update', '--disable-sync'] });
    try {
        const views = [];
        for (const [mode, scenario, width, height] of [
            ['local', 'hold', 1440, 1100],
            ['remote', 'hold', 390, 844],
            ['local', 'pass', 1200, 960],
        ]) {
            const page = await browser.newPage({ viewport: { width, height } });
            const network = [];
            await page.route(/^https?:/, route => {
                network.push(route.request().url());
                return route.abort();
            });
            const file = pathToFileURL(path.join(output, mode, scenario + '.html')).href;
            await page.goto(file);
            await page.getByRole('heading', { name: scenario.toUpperCase(), exact: true }).waitFor();
            assert.equal(await page.locator('section.scope').count(), 3);
            assert.equal(await page.locator('table').count(), 3);
            assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth));
            assert(!network.length);
            await page.screenshot({ path: path.join(output, `html-${mode}-${scenario}-${width}.png`), fullPage: true });
            views.push({ mode, scenario, width, height });
            await page.close();
        }
        const checked = new Set();
        const errors = new Map();
        if (dashboard) {
            const dashboardViewport = { width: 1440, height: 3000 };
            const page = await browser.newPage({ viewport: dashboardViewport });
            const origin = new URL(dashboard).origin;
            const seen = new Set();
            await page.route(/^https?:/, route => new URL(route.request().url()).origin === origin
                ? route.continue() : route.abort());
            page.on('response', async response => {
                if (new URL(response.url()).pathname !== '/api/ds/query') return;
                try {
                    const payload = await response.json();
                    const queries = response.request().postDataJSON().queries;
                    for (const query of queries) {
                        if (!query.expr || !query.expr.includes('shadow_')) continue;
                        seen.add(query.expr);
                        const result = payload.results?.[query.refId];
                        if (result?.error) errors.set(query.expr, result.error);
                        if (result?.frames?.some(frame => frame.data.values.some((column, index) =>
                            frame.schema.fields[index].type === 'number' && column.some(value => typeof value === 'number' && Number.isFinite(value))))) {
                            checked.add(query.expr);
                        }
                    }
                } catch {
                    // Grafana cancels offscreen queries as panels enter the viewport.
                }
            });
            await page.goto(dashboard);
            const panels = ['실행 시간 평균', '평균 실행 시간 개선율', '실행 시간 백분위 추정', '실행 비교 표본 수',
                '값 일치율과 시간 퇴행률', '값·시간 판정 건수', '비교 종료 상태별 처리량', '표본 선택과 생략',
                '리포트 전달과 실패', '후보 큐와 리포트 대기열', '후보 큐 대기 시간', '원격 HTTP 왕복 시간'];
            const headings = panels.map(name => page.getByRole('heading', { name, exact: true }));
            await Promise.all(headings.map(heading => heading.waitFor({ timeout: 25000 })));
            await page.getByText('orders-source / final / to-be', { exact: true }).first().waitFor();
            for (let retry = 0; retry < 20 && checked.size < 19; retry++) {
                await page.waitForTimeout(300);
            }
            assert.equal(errors.size, 0, [...errors.values()].join('\n'));
            assert(checked.size >= 19, `Grafana returned populated frames for ${checked.size}/${seen.size} expressions`);
            const screenshotHeight = 1100;
            for (const [panel, filename] of [[0, 'grafana-execution.png'], [5, 'grafana-verdicts.png'],
                [11, 'grafana-transport.png']]) {
                const box = await headings[panel].boundingBox();
                assert(box.y > 0 && box.y < dashboardViewport.height, `Panel out of view: ${panels[panel]}`);
                const y = panel === 0 ? 0 : Math.max(0, Math.min(box.y - 100, dashboardViewport.height - screenshotHeight));
                await page.screenshot({ path: path.join(output, filename),
                    clip: { x: 0, y: Math.floor(y), width: dashboardViewport.width, height: screenshotHeight } });
            }
            await page.close();
        }
        const snapshotRows = new Map();
        if (snapshotDashboard) {
            const expected = JSON.parse(fs.readFileSync(expectedPath, 'utf8'));
            const errors = [];
            const page = await browser.newPage({ viewport: { width: 1440, height: 2800 } });
            const origin = new URL(snapshotDashboard).origin;
            await page.route(/^https?:/, route => new URL(route.request().url()).origin === origin
                ? route.continue() : route.abort());
            page.on('response', async response => {
                if (new URL(response.url()).pathname !== '/api/ds/query') return;
                try {
                    const payload = await response.json();
                    const queries = response.request().postDataJSON().queries;
                    for (const query of queries) {
                        const name = query.expr?.split('{')[0];
                        if (!expected[name]) continue;
                        const result = payload.results[query.refId];
                        assert(!result.error, result.error);
                        const wanted = new Map();
                        const dimensions = Object.keys(expected[name][0].labels)
                            .filter(key => !['__name__', 'instance', 'job'].includes(key)).sort();
                        const rowKey = labels => JSON.stringify(dimensions.map(key => labels[key]));
                        for (const row of expected[name]) {
                            const key = rowKey(row.labels);
                            assert(!wanted.has(key), name + ' duplicate Prometheus row ' + key);
                            wanted.set(key, row.value);
                        }
                        const checkedRows = [];
                        for (const frame of result.frames) {
                            const fields = frame.schema.fields;
                            const valueIndex = fields.findIndex(field => field.type === 'number');
                            const values = frame.data.values[valueIndex];
                            assert(values, name + ' numeric data is missing');
                            values.forEach((value, index) => {
                                const labels = { ...fields[valueIndex].labels };
                                fields.forEach((field, column) => {
                                    if (dimensions.includes(field.name)) labels[field.name] = frame.data.values[column][index];
                                });
                                const key = rowKey(labels);
                                assert(wanted.has(key), name + ' unexpected or duplicate Grafana row ' + key);
                                assert(Math.abs(value - wanted.get(key)) < 1e-8, name + ' Grafana row value ' + key);
                                checkedRows.push({ labels: Object.fromEntries(dimensions.map(label => [label, labels[label]])), value });
                                wanted.delete(key);
                            });
                        }
                        assert.equal(wanted.size, 0, name + ' missing Grafana rows');
                        snapshotRows.set(name, checkedRows);
                    }
                } catch (error) {
                    errors.push(error.message);
                }
            });
            await page.goto(snapshotDashboard);
            for (const name of ['보고서 수집 기간 (UTC)', '보고서 판정', '값·시간 분모와 건수',
                '값 일치율과 시간 퇴행률', '짝지은 실행 시간 통계', '실행 시간 개선율', '수집·실패·전달 건수',
                '구간 구조와 바인딩', '비교 종료 상태', '표본 선택과 생략', '값·시간 축 활성 상태',
                '백분위 계산 방식 (0 정확 · 1 근사)', '백분위 참값 범위', '백분위 개선율 범위']) {
                await page.getByRole('heading', { name, exact: true }).waitFor({ timeout: 25000 });
            }
            await page.getByText('HOLD', { exact: true }).first().waitFor();
            await page.getByText('step.shipping', { exact: true }).first().waitFor();
            for (let retry = 0; retry < 20 && snapshotRows.size < Object.keys(expected).length; retry++) {
                await page.waitForTimeout(300);
            }
            assert.deepEqual(errors, []);
            assert.equal(snapshotRows.size, Object.keys(expected).length, 'snapshot Grafana numeric table responses');
            await page.screenshot({ path: path.join(output, 'grafana-snapshot.png'), fullPage: true });
            await page.close();
        }
        process.stdout.write(JSON.stringify({ htmlViewports: views, grafanaPopulatedExpressions: checked.size,
            grafanaVerifiedSnapshotExpressions: snapshotRows.size,
            grafanaVerifiedSnapshotRows: [...snapshotRows.values()].reduce((sum, rows) => sum + rows.length, 0),
            snapshotRows: Object.fromEntries(snapshotRows) }));
    } finally {
        await browser.close();
    }
}

main().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
