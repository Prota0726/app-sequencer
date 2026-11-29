const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const crypto = require('node:crypto');

const SOURCE = fs.readFileSync(path.join(__dirname, 'Code.gs'), 'utf8');
const SPREADSHEET_ID = '1M5SnnZIulAPbIFZAgjQeqFYX6S4NYA6-blcEpq5TlM0';
const TOKEN = 'unit-test-token-that-is-not-a-real-secret';
const HEADERS = [
  '發生時間', 'App 名稱', '套件名稱', '來源', '排程時間', '步驟', '結果',
  '錯誤訊息', '裝置', '執行 ID', '事件 ID', '上傳時間', '原始時間戳（毫秒）'
];
const DNS_BASE_HEADERS = [
  '查詢時間（台北）', '來源 App', '查詢網域', '查詢類型', '回覆 IP（全部）', '回覆摘要',
  'DNS 伺服器', '延遲（毫秒）', 'TTL（秒）', '傳輸狀態', '快取命中', '已封鎖',
  '解析器 ID', 'DNS 類型代碼', 'UID', '套件名稱', '紀錄 ID', '原始時間戳（毫秒）',
  '封鎖清單', '上游封鎖', '代理 ID', '中繼伺服器', '區域', '原始訊息'
];
const DNS_HEADERS = DNS_BASE_HEADERS.concat([
  '事件 ID', '執行 ID', '區間開始（台北）', '區間結束（台北）', '裝置',
  '擷取時間（台北）', '上傳時間（台北）', '原始旗標', '原始解析器', '回應時間（毫秒）',
  'DNSSEC OK', 'DNSSEC 驗證通過', '封鎖目標', 'ECH', '封鎖原因'
]);

function event(overrides = {}) {
  return {
    eventId: 'event-1',
    occurredAt: 1795910400000,
    appName: '範例 App',
    packageName: 'com.example.app',
    source: 'manual',
    scheduledAt: null,
    stepIndex: 1,
    stepCount: 2,
    result: 'launch_requested',
    error: '',
    runId: 'run-1',
    device: 'Pixel 10 Pro',
    ...overrides
  };
}

function dnsEvent(overrides = {}, dataOverrides = {}) {
  return {
    eventId: 'a'.repeat(64),
    runId: '7a9b8838-79bd-46a2-8f9a-9f9dcdfaa78c',
    windowStart: 1795910400000,
    windowEnd: 1795910410000,
    capturedAt: 1795910415000,
    device: 'Pixel 10 Pro',
    data: {
      id: 1, uid: 10001, appName: '範例 App', packageName: 'com.example.app',
      queryStr: 'example.com', time: 1795910405000, flag: 'TW', resolver: 'CacheSystem:192.0.2.53',
      latency: 25, ttl: 300, typeName: 'IPv4', isBlocked: 0, blockLists: '', serverIP: '192.0.2.53',
      proxyId: 'Base', relayIP: '', responseTime: 25, response: '192.0.2.1', status: 'COMPLETE',
      dnsType: 2, responseIps: '192.0.2.1', resolverId: 'System', msg: 'no error',
      upstreamBlock: 0, region: 'TPE', isCached: 1, dnssecOk: 1, dnssecValid: 1,
      blockedTarget: '', isEch: 0, blockedReason: '', ...dataOverrides
    },
    ...overrides
  };
}

function harness(options = {}) {
  const properties = new Map(options.noToken ? [] : [['INGEST_TOKEN', TOKEN]]);
  const trace = [];
  const writes = [];
  const formats = [];
  const state = {
    locked: false,
    busy: false,
    openCount: 0,
    released: 0,
    beforeWrite: null,
    throwOnWrite: false,
    hasSheet: options.hasSheet !== false,
    hasDnsSheet: options.hasDnsSheet !== false
  };
  function makeSheet(name, headers, columnCount, empty) {
  const sheet = {
    name,
    rows: empty ? [] : [headers.slice()],
    maxRows: options.maxRows || 100,
    maxColumns: columnCount,
    formulas: new Map(),
    filter: null,
    widths: [],
    frozen: 0,
    getLastRow() { return this.rows.length; },
    getMaxRows() { return this.maxRows; },
    getMaxColumns() { return this.maxColumns; },
    insertColumnsAfter(after, count) {
      assert.equal(after, this.maxColumns);
      this.maxColumns += count;
    },
    insertRowsAfter(after, count) {
      assert.equal(after, this.maxRows);
      this.maxRows += count;
    },
    setFrozenRows(count) { this.frozen = count; },
    setRowHeight(row, height) { this.rowHeight = [row, height]; },
    setColumnWidth(column, width) { this.widths[column - 1] = width; },
    getFilter() { return this.filter; },
    getRange(startRow, startColumn, rowCount, columnCount) {
      assert.ok(startRow > 0 && startColumn > 0 && rowCount > 0 && columnCount > 0);
      assert.ok(startRow + rowCount - 1 <= this.maxRows);
      assert.ok(startColumn + columnCount - 1 <= this.maxColumns);
      return {
        getValues() {
          trace.push(startColumn === 11 ? 'readIds' : 'readHeaders');
          return Array.from({ length: rowCount }, function(unused, rowOffset) {
            return Array.from({ length: columnCount }, function(ignored, columnOffset) {
              return sheet.rows[startRow + rowOffset - 1]?.[startColumn + columnOffset - 1] ?? '';
            });
          });
        },
        getFormulas() {
          return Array.from({ length: rowCount }, function(unused, rowOffset) {
            return Array.from({ length: columnCount }, function(ignored, columnOffset) {
              return sheet.formulas.get((startRow + rowOffset) + ':' + (startColumn + columnOffset)) || '';
            });
          });
        },
        setValues(values) {
          assert.equal(state.locked, true);
          assert.equal(values.length, rowCount);
          trace.push('write');
          if (state.beforeWrite) {
            const callback = state.beforeWrite;
            state.beforeWrite = null;
            callback();
          }
          if (state.throwOnWrite) {
            throw new Error('Sensitive internal detail must not escape');
          }
          const copied = JSON.parse(JSON.stringify(values));
          writes.push(copied);
          copied.forEach(function(row, rowOffset) {
            assert.equal(row.length, columnCount);
            const targetRow = startRow + rowOffset - 1;
            sheet.rows[targetRow] ||= [];
            row.forEach(function(value, columnOffset) {
              sheet.rows[targetRow][startColumn + columnOffset - 1] = value;
              sheet.formulas.delete((targetRow + 1) + ':' + (startColumn + columnOffset));
            });
          });
          return this;
        },
        setBackground(color) { sheet.background = color; return this; },
        setFontColor(color) { sheet.fontColor = color; return this; },
        setFontWeight(weight) { sheet.fontWeight = weight; return this; },
        setNumberFormat(format) {
          formats.push({ sheetName: name, startRow, startColumn, rowCount, columnCount, format });
          return this;
        },
        createFilter() { sheet.filter = { startRow, startColumn, rowCount, columnCount }; return this; }
      };
    }
  };
  return sheet;
  }
  const sheet = makeSheet('APP使用紀錄', HEADERS, 26, options.empty);
  const dnsSheet = makeSheet('DNS紀錄', options.legacyDns ? DNS_BASE_HEADERS : DNS_HEADERS,
    options.legacyDns ? 26 : DNS_HEADERS.length, options.emptyDns);
  const context = vm.createContext({
    PropertiesService: {
      getScriptProperties() {
        return {
          getProperty(key) { return properties.has(key) ? properties.get(key) : null; },
          setProperty(key, value) { properties.set(key, value); }
        };
      }
    },
    LockService: {
      getScriptLock() {
        return {
          tryLock(timeout) {
            assert.equal(timeout, 10000);
            trace.push('acquire');
            if (state.busy || state.locked) {
              return false;
            }
            state.locked = true;
            return true;
          },
          releaseLock() {
            assert.equal(state.locked, true);
            state.locked = false;
            state.released += 1;
            trace.push('release');
          }
        };
      }
    },
    SpreadsheetApp: {
      openById(spreadsheetId) {
        assert.equal(spreadsheetId, SPREADSHEET_ID);
        assert.equal(state.locked, true);
        state.openCount += 1;
        return {
          getSheetByName(name) {
            assert.ok(name === 'APP使用紀錄' || name === 'DNS紀錄');
            if (name === 'DNS紀錄') return state.hasDnsSheet ? dnsSheet : null;
            return state.hasSheet ? sheet : null;
          },
          insertSheet(name) {
            assert.ok(name === 'APP使用紀錄' || name === 'DNS紀錄');
            if (name === 'DNS紀錄') {
              state.hasDnsSheet = true;
              return dnsSheet;
            }
            state.hasSheet = true;
            return sheet;
          }
        };
      },
      flush() {
        assert.equal(state.locked, true);
        trace.push('flush');
      }
    },
    Utilities: {
      getUuid: crypto.randomUUID,
      newBlob(contents) { return { getBytes() { return Buffer.from(contents, 'utf8'); } }; },
      formatDate(date, timeZone, format) {
        assert.equal(timeZone, 'Asia/Taipei');
        assert.equal(format, 'yyyy-MM-dd HH:mm:ss.SSS');
        return new Date(date.getTime() + 8 * 60 * 60 * 1000).toISOString().slice(0, -1).replace('T', ' ');
      }
    },
    ContentService: {
      MimeType: { JSON: 'application/json' },
      createTextOutput(contents) {
        return {
          contents,
          setMimeType(mimeType) { this.mimeType = mimeType; return this; }
        };
      }
    }
  });
  vm.runInContext(SOURCE, context, { filename: 'Code.gs' });
  function post(events = [event()], overrides = {}) {
    const payload = { token: TOKEN, spreadsheetId: SPREADSHEET_ID, events, ...overrides };
    const output = context.doPost({ postData: { contents: JSON.stringify(payload), type: 'application/json' } });
    assert.equal(output.mimeType, 'application/json');
    return JSON.parse(output.contents);
  }
  return { context, properties, sheet, dnsSheet, state, trace, writes, formats, post };
}

test('setup initializes the fixed sheet, formatting and a non-returned token', function() {
  const instance = harness({ noToken: true, empty: true, hasSheet: false });
  const result = instance.context.setup();
  assert.equal(result.ok, true);
  assert.deepEqual(instance.sheet.rows[0], HEADERS);
  assert.equal(instance.sheet.frozen, 1);
  assert.equal(instance.sheet.background, '#e5e7eb');
  assert.equal(instance.sheet.widths.length, 13);
  assert.equal(instance.sheet.filter.columnCount, 13);
  const secret = instance.properties.get('INGEST_TOKEN');
  assert.match(secret, /^[a-f0-9-]{72}$/);
  assert.equal(JSON.stringify(result).includes(secret), false);
  instance.context.setup();
  assert.equal(instance.properties.get('INGEST_TOKEN'), secret);
  assert.equal(instance.sheet.rows.length, 1);
  assert.equal(instance.state.released, 2);
});

test('setup never overwrites an existing blank property and refuses unrelated headers', function() {
  const instance = harness();
  instance.properties.set('INGEST_TOKEN', '');
  instance.context.setup();
  assert.equal(instance.properties.get('INGEST_TOKEN'), '');
  instance.sheet.rows[0][0] = 'Existing unrelated data';
  assert.throws(function() { instance.context.setup(); }, /header_mismatch/);
  assert.equal(instance.sheet.rows[0][0], 'Existing unrelated data');
  assert.equal(instance.state.locked, false);
});

test('wrong, missing, malformed or oversized tokens do not open the spreadsheet', function() {
  const instance = harness();
  for (const token of ['wrong', undefined, null, 123, TOKEN + '\u0000', 'x'.repeat(257)]) {
    assert.deepEqual(instance.post([event()], { token }), { ok: false, error: 'unauthorized', retryable: false });
  }
  assert.equal(instance.state.openCount, 0);
  assert.equal(instance.writes.length, 0);
});

test('missing setup and spreadsheet overrides fail safely', function() {
  assert.equal(harness({ noToken: true }).post().error, 'setup_required');
  const instance = harness();
  assert.equal(instance.post([event()], { spreadsheetId: 'another-spreadsheet' }).error, 'spreadsheet_mismatch');
  assert.equal(instance.state.openCount, 0);
  assert.equal(harness({ hasSheet: false }).post().error, 'setup_required');
});

test('successful ACK contains exact IDs and the expected 13-column Chinese row', function() {
  const instance = harness();
  assert.deepEqual(instance.post(), {
    ok: true,
    spreadsheetId: SPREADSHEET_ID,
    sheetName: 'APP使用紀錄',
    acceptedEventIds: ['event-1']
  });
  const row = instance.sheet.rows[1];
  assert.equal(row.length, 13);
  assert.equal(row[0], '2026-11-29 08:00:00.000');
  assert.equal(row[1], '範例 App');
  assert.equal(row[3], '手動');
  assert.equal(row[4], '');
  assert.equal(row[5], '1/2');
  assert.equal(row[6], '已送出啟動要求');
  assert.equal(row[9], 'run-1');
  assert.equal(row[10], 'event-1');
  assert.match(row[11], /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}$/);
  assert.equal(row[12], 1795910400000);
  assert.deepEqual(instance.trace.slice(-3), ['write', 'flush', 'release']);
});

test('retries and duplicate IDs acknowledge each ID once without overwriting earlier rows', function() {
  const instance = harness();
  const first = event();
  const second = event({ eventId: 'event-2' });
  assert.deepEqual(instance.post([first, first, second]).acceptedEventIds, ['event-1', 'event-2']);
  assert.equal(instance.sheet.rows.length, 3);
  const writesBeforeRetry = instance.writes.length;
  assert.deepEqual(instance.post([event({ appName: 'Do not replace' }), second]).acceptedEventIds, ['event-1', 'event-2']);
  assert.equal(instance.sheet.rows.length, 3);
  assert.equal(instance.sheet.rows[1][1], '範例 App');
  assert.equal(instance.writes.length, writesBeforeRetry);
});

test('a missing field in any event rejects the whole batch before opening the sheet', function() {
  for (const field of Object.keys(event())) {
    const instance = harness();
    const incomplete = event({ eventId: 'event-2' });
    delete incomplete[field];
    assert.equal(instance.post([event(), incomplete]).error, 'invalid_event', field);
    assert.equal(instance.state.openCount, 0, field);
    assert.equal(instance.writes.length, 0, field);
  }
});

test('timestamp, enum, step, string type and length constraints reject invalid events', function() {
  const invalid = [
    { occurredAt: 1795910400 }, { occurredAt: '1795910400000' }, { occurredAt: 1795910400000.5 },
    { occurredAt: 4102444800000 }, { occurredAt: null }, { scheduledAt: 'tomorrow' },
    { source: 'auto' }, { result: 'success' }, { stepIndex: 0 }, { stepIndex: 3 },
    { stepCount: 1001 }, { stepCount: 1.5 }, { eventId: '=SUM(1)' }, { runId: '' },
    { appName: 123 }, { appName: ' '.repeat(3) }, { appName: 'x'.repeat(129) },
    { packageName: 'x'.repeat(256) }, { device: 'x'.repeat(257) }, { error: null },
    { error: 'x'.repeat(2001) }, { device: 'bad\u0000device' }
  ];
  for (const overrides of invalid) {
    const instance = harness();
    assert.equal(instance.post([event(overrides)]).error, 'invalid_event', JSON.stringify(overrides));
    assert.equal(instance.state.openCount, 0);
  }
});

test('batch count and UTF-8 byte limits are enforced independently of character count', function() {
  const instance = harness();
  for (const events of [[], null, {}, Array.from({ length: 51 }, function(unused, index) { return event({ eventId: 'event-' + index }); })]) {
    assert.equal(instance.post(events).error, 'invalid_batch');
  }
  assert.equal(instance.post([event()], { padding: 'x'.repeat(128 * 1024) }).error, 'payload_too_large');
  assert.equal(instance.post([event()], { padding: '中'.repeat(45000) }).error, 'payload_too_large');
  assert.equal(instance.state.openCount, 0);
});

test('invalid JSON, missing request body and non-object payloads fail without writes', function() {
  const instance = harness();
  for (const contents of ['{', 'null', '[]', '42']) {
    assert.equal(JSON.parse(instance.context.doPost({ postData: { contents } }).contents).ok, false);
  }
  assert.equal(JSON.parse(instance.context.doPost().contents).error, 'invalid_request');
  assert.equal(instance.state.openCount, 0);
});

test('formula-like and leading-control text is escaped while raw epoch remains numeric', function() {
  const instance = harness();
  for (const [index, prefix] of ['=HYPERLINK("https://example.com")', '+cmd', '-1', '@SUM(1)', '  =1', '\tformula', '\nformula'].entries()) {
    const suspicious = event({ eventId: 'event-' + index, appName: prefix, packageName: prefix, error: prefix, device: prefix });
    assert.equal(instance.post([suspicious]).ok, true);
    const row = instance.sheet.rows[index + 1];
    for (const column of [1, 2, 7, 8]) {
      assert.equal(row[column], "'" + prefix);
    }
    assert.equal(typeof row[12], 'number');
  }
  assert.ok(instance.formats.some(function(format) { return format.startColumn === 1 && format.columnCount === 12 && format.format === '@'; }));
});

test('scheduled failures display Chinese status and formatted schedule time', function() {
  const instance = harness();
  assert.equal(instance.post([event({ source: 'scheduled', scheduledAt: 1795910400000, result: 'launch_failed', error: '無法啟動' })]).ok, true);
  assert.equal(instance.sheet.rows[1][3], '排程');
  assert.equal(instance.sheet.rows[1][4], '2026-11-29 08:00:00.000');
  assert.equal(instance.sheet.rows[1][6], '啟動失敗');
  assert.equal(instance.sheet.rows[1][7], '無法啟動');
});

test('a busy lock does not open a sheet, write, or release another request lock', function() {
  const instance = harness();
  instance.state.busy = true;
  assert.deepEqual(instance.post(), { ok: false, error: 'busy', retryable: true });
  assert.equal(instance.state.openCount, 0);
  assert.equal(instance.state.released, 0);
  assert.equal(instance.writes.length, 0);
});

test('overlapping requests cannot both append the same event and a retry receives ACK', function() {
  const instance = harness();
  let overlappingResult;
  instance.state.beforeWrite = function() { overlappingResult = instance.post(); };
  assert.equal(instance.post().ok, true);
  assert.equal(overlappingResult.error, 'busy');
  assert.equal(instance.sheet.rows.length, 2);
  assert.deepEqual(instance.post().acceptedEventIds, ['event-1']);
  assert.equal(instance.sheet.rows.length, 2);
  assert.equal(instance.state.locked, false);
});

test('internal write errors release locks and never leak error details', function() {
  const instance = harness();
  instance.state.throwOnWrite = true;
  assert.deepEqual(instance.post(), { ok: false, error: 'internal_error', retryable: true });
  assert.equal(instance.state.locked, false);
  assert.equal(instance.state.released, 1);
  assert.equal(instance.sheet.rows.length, 1);
});

test('header mismatches reject appends without changing existing data', function() {
  const instance = harness();
  instance.sheet.rows[0][10] = 'Wrong event ID column';
  assert.equal(instance.post().error, 'header_mismatch');
  assert.equal(instance.writes.length, 0);
  assert.equal(instance.state.locked, false);
});

test('the receiver expands row capacity for a full valid batch', function() {
  const instance = harness({ maxRows: 2 });
  const events = Array.from({ length: 50 }, function(unused, index) { return event({ eventId: 'event-' + index }); });
  assert.equal(instance.post(events).acceptedEventIds.length, 50);
  assert.equal(instance.sheet.rows.length, 51);
  assert.equal(instance.sheet.maxRows, 51);
  assert.equal(instance.writes.length, 1);
});

test('GET never appends or returns private configuration, rows or secrets', function() {
  const instance = harness();
  const response = instance.context.doGet({ parameter: { token: TOKEN, action: 'append', event: JSON.stringify(event()) } });
  assert.deepEqual(JSON.parse(response.contents), { ok: true, service: 'app-usage-ingest', features: ['app_usage', 'dns'] });
  assert.equal(response.contents.includes(TOKEN), false);
  assert.equal(response.contents.includes(SPREADSHEET_ID), false);
  assert.equal(instance.state.openCount, 0);
  assert.equal(instance.writes.length, 0);
});

test('manifest uses deployer identity, anonymous endpoint and only spreadsheet OAuth scope', function() {
  const manifest = JSON.parse(fs.readFileSync(path.join(__dirname, 'appsscript.json'), 'utf8'));
  assert.equal(manifest.timeZone, 'Asia/Taipei');
  assert.equal(manifest.runtimeVersion, 'V8');
  assert.deepEqual(manifest.webapp, { executeAs: 'USER_DEPLOYING', access: 'ANYONE_ANONYMOUS' });
  assert.deepEqual(manifest.oauthScopes, ['https://www.googleapis.com/auth/spreadsheets']);
});

test('DNS setup appends only missing empty headers and preserves legacy rows and layout', function() {
  const instance = harness({ legacyDns: true });
  const originalRow = DNS_BASE_HEADERS.map(function(header, index) { return 'legacy-' + index; });
  instance.dnsSheet.rows.push(originalRow.slice());
  instance.dnsSheet.filter = { existing: true };
  instance.dnsSheet.frozen = 2;
  assert.equal(instance.context.setup().ok, true);
  assert.deepEqual(instance.dnsSheet.rows[0], DNS_HEADERS);
  assert.deepEqual(instance.dnsSheet.rows[1], originalRow);
  assert.deepEqual(instance.dnsSheet.filter, { existing: true });
  assert.equal(instance.dnsSheet.frozen, 2);
  assert.equal(instance.dnsSheet.maxColumns, 39);
  assert.equal(instance.properties.get('INGEST_TOKEN'), TOKEN);
  assert.equal(instance.writes.length, 15);
  instance.context.setup();
  assert.equal(instance.writes.length, 15);
});

test('DNS setup refuses occupied extension columns including formulas returning empty text', function() {
  for (const occupation of ['header', 'data', 'formula']) {
    const instance = harness({ legacyDns: true });
    instance.dnsSheet.rows.push([]);
    if (occupation === 'header') instance.dnsSheet.rows[0][24] = 'User column';
    if (occupation === 'data') instance.dnsSheet.rows[1][24] = 'Keep me';
    if (occupation === 'formula') instance.dnsSheet.formulas.set('2:25', '=""');
    const original = JSON.stringify(instance.dnsSheet.rows);
    assert.throws(function() { instance.context.setup(); },
      occupation === 'header' ? /header_mismatch/ : /dns_columns_not_empty/);
    assert.equal(JSON.stringify(instance.dnsSheet.rows), original);
    assert.equal(instance.dnsSheet.maxColumns, 26);
    assert.equal(instance.writes.length, 0);
    assert.equal(instance.state.locked, false);
  }
});

test('DNS setup rejects changed legacy headers and initializes a missing sheet', function() {
  const mismatched = harness({ legacyDns: true });
  mismatched.dnsSheet.rows[0][0] = 'Unexpected header';
  assert.throws(function() { mismatched.context.setup(); }, /header_mismatch/);
  assert.equal(mismatched.writes.length, 0);
  const fresh = harness({ hasDnsSheet: false, emptyDns: true });
  assert.equal(fresh.context.setup().ok, true);
  assert.deepEqual(fresh.dnsSheet.rows[0], DNS_HEADERS);
  assert.equal(fresh.dnsSheet.frozen, 1);
  assert.equal(fresh.dnsSheet.filter.columnCount, 39);
});

test('DNS requests require migrated headers without affecting the original APP endpoint', function() {
  const instance = harness({ legacyDns: true });
  assert.equal(instance.post([dnsEvent()], { kind: 'dns' }).error, 'setup_required');
  assert.equal(instance.post().ok, true);
  assert.equal(instance.post([event({ eventId: 'explicit-app' })], { kind: 'app_usage' }).ok, true);
  assert.equal(instance.post([event()], { kind: 'other' }).error, 'invalid_kind');
  assert.equal(harness({ hasDnsSheet: false }).post([dnsEvent()], { kind: 'dns' }).error, 'setup_required');
  instance.context.setup();
  assert.equal(instance.post([dnsEvent()], { kind: 'dns' }).ok, true);
  assert.equal(instance.sheet.rows.length, 3);
  assert.equal(instance.dnsSheet.rows.length, 2);
});

test('DNS ACK and all 39 columns preserve original values and Taipei numeric dates', function() {
  const instance = harness();
  const source = dnsEvent({}, {
    isBlocked: 1, blockLists: 'list', relayIP: '192.0.2.2', upstreamBlock: 1,
    blockedTarget: 'blocked.example', isEch: 1, blockedReason: 'rule'
  });
  assert.deepEqual(instance.post([source], { kind: 'dns' }), {
    ok: true, spreadsheetId: SPREADSHEET_ID, sheetName: 'DNS紀錄', acceptedEventIds: [source.eventId]
  });
  const serial = function(timestamp) { return timestamp / 86400000 + 25569 + 8 / 24; };
  const row = instance.dnsSheet.rows[1];
  assert.deepEqual(row.slice(0, 30), [
    serial(source.data.time), '範例 App', 'example.com', 'IPv4', '192.0.2.1', '192.0.2.1',
    '192.0.2.53', 25, 300, 'COMPLETE', '是', '是', 'System', 2, 10001, 'com.example.app',
    1, 1795910405000, 'list', '是', 'Base', '192.0.2.2', 'TPE', 'no error', source.eventId,
    source.runId, serial(source.windowStart), serial(source.windowEnd), 'Pixel 10 Pro', serial(source.capturedAt)
  ]);
  assert.equal(typeof row[30], 'number');
  assert.deepEqual(row.slice(31), ['TW', 'CacheSystem:192.0.2.53', 25, '是', '是', 'blocked.example', '是', 'rule']);
  assert.equal(row.length, 39);
  for (const column of [1, 27, 28, 30, 31]) {
    assert.ok(instance.formats.some(function(format) {
      return format.sheetName === 'DNS紀錄' && format.startColumn === column &&
        format.columnCount === 1 && format.format === 'yyyy-mm-dd hh:mm:ss.000';
    }));
  }
  assert.equal(instance.sheet.rows.length, 1);
  assert.deepEqual(instance.trace.slice(-3), ['write', 'flush', 'release']);
});

test('DNS deduplicates event IDs in column Y while retaining historical rows without IDs', function() {
  const instance = harness();
  const legacyRow = Array.from({ length: 24 }, function(unused, index) { return 'old-' + index; });
  instance.dnsSheet.rows.push(legacyRow.slice());
  const first = dnsEvent();
  const second = dnsEvent({ eventId: 'b'.repeat(64) });
  assert.deepEqual(instance.post([first, first, second], { kind: 'dns' }).acceptedEventIds,
    [first.eventId, second.eventId]);
  assert.equal(instance.dnsSheet.rows.length, 4);
  assert.deepEqual(instance.dnsSheet.rows[1], legacyRow);
  assert.equal(instance.post([dnsEvent({}, { queryStr: 'must-not-replace.example' })], { kind: 'dns' }).ok, true);
  assert.equal(instance.dnsSheet.rows[2][2], 'example.com');
  assert.equal(instance.dnsSheet.rows.length, 4);
  assert.equal(instance.writes.length, 1);
});

test('DNS requires every envelope field and exactly the original 31 data fields', function() {
  for (const section of ['envelope', 'data']) {
    for (const field of Object.keys(section === 'data' ? dnsEvent().data : dnsEvent())) {
      const instance = harness();
      const incomplete = dnsEvent({ eventId: 'b'.repeat(64) });
      delete (section === 'data' ? incomplete.data : incomplete)[field];
      assert.equal(instance.post([dnsEvent(), incomplete], { kind: 'dns' }).error, 'invalid_event', section + '.' + field);
      assert.equal(instance.state.openCount, 0);
      assert.equal(instance.writes.length, 0);
    }
  }
  for (const data of [null, [], { ...dnsEvent().data, unexpected: 'no' }]) {
    assert.equal(harness().post([dnsEvent({ data })], { kind: 'dns' }).error, 'invalid_event');
  }
});

test('DNS enforces integer booleans, numeric ranges, text types and exact text length limits', function() {
  const textLimits = {
    appName: 512, packageName: 255, queryStr: 1024, flag: 64, resolver: 2048,
    typeName: 256, blockLists: 8192, serverIP: 2048, proxyId: 256, relayIP: 2048,
    response: 32768, status: 128, responseIps: 16384, resolverId: 1024, msg: 8192,
    region: 128, blockedTarget: 2048, blockedReason: 4096
  };
  for (const [field, limit] of Object.entries(textLimits)) {
    assert.equal(harness().post([dnsEvent({}, { [field]: 'x'.repeat(limit) })], { kind: 'dns' }).ok, true, field);
    for (const value of ['x'.repeat(limit + 1), null, 123, 'bad\u0000text']) {
      const instance = harness();
      assert.equal(instance.post([dnsEvent({}, { [field]: value })], { kind: 'dns' }).error, 'invalid_event', field);
      assert.equal(instance.state.openCount, 0);
    }
  }
  for (const field of ['isBlocked', 'upstreamBlock', 'isCached', 'dnssecOk', 'dnssecValid', 'isEch']) {
    for (const value of [true, false, '1', -1, 2, 0.5, null]) {
      assert.equal(harness().post([dnsEvent({}, { [field]: value })], { kind: 'dns' }).error, 'invalid_event', field);
    }
  }
  for (const overrides of [
    { id: -1 }, { id: Number.MAX_SAFE_INTEGER + 1 }, { uid: -2 }, { uid: 2147483648 },
    { dnsType: 2147483648 }, { latency: -2 }, { responseTime: '25' }, { ttl: -1 },
    { ttl: 4294967296 }, { ttl: 1.5 }, { time: '1795910405000' }
  ]) {
    assert.equal(harness().post([dnsEvent({}, overrides)], { kind: 'dns' }).error, 'invalid_event');
  }
  assert.equal(harness().post([dnsEvent({}, {
    id: Number.MAX_SAFE_INTEGER, uid: -1, dnsType: -1, latency: -1, responseTime: -1, ttl: 4294967295
  })], { kind: 'dns' }).ok, true);
});

test('DNS validates SHA-256 IDs, UUIDs, epoch milliseconds and ordered capture windows', function() {
  for (const overrides of [
    { eventId: 'A'.repeat(64) }, { eventId: 'a'.repeat(63) }, { eventId: 'g'.repeat(64) },
    { runId: 'run-1' }, { runId: '=formula' }, { device: '' }, { device: 'x'.repeat(257) },
    { windowStart: 1795910400 }, { windowStart: 946684799999 }, { windowStart: null },
    { windowEnd: 4102444800000 }, { windowEnd: 1795910410000.5 },
    { capturedAt: '1795910415000' }, { windowStart: 1795910420000 }, { capturedAt: 1795910400000 }
  ]) {
    const instance = harness();
    assert.equal(instance.post([dnsEvent(overrides)], { kind: 'dns' }).error, 'invalid_event', JSON.stringify(overrides));
    assert.equal(instance.state.openCount, 0);
  }
  for (const time of [1795910399999, 1795910410000, 1795910410001]) {
    assert.equal(harness().post([dnsEvent({}, { time })], { kind: 'dns' }).error, 'invalid_event');
  }
  for (const time of [1795910400000, 1795910409999]) {
    assert.equal(harness().post([dnsEvent({}, { time })], { kind: 'dns' }).ok, true);
  }
});

test('DNS escapes all untrusted textual cells without converting numeric fields to text', function() {
  const instance = harness();
  const suspicious = dnsEvent({ device: '=DEVICE()' });
  for (const field of Object.keys(suspicious.data)) {
    if (typeof suspicious.data[field] === 'string') suspicious.data[field] = '=FORMULA()';
  }
  assert.equal(instance.post([suspicious], { kind: 'dns' }).ok, true);
  const row = instance.dnsSheet.rows[1];
  for (const column of [2, 3, 4, 5, 6, 7, 10, 13, 16, 19, 21, 22, 23, 24, 32, 33, 37, 39]) {
    assert.equal(row[column - 1], "'=FORMULA()", String(column));
  }
  assert.equal(row[28], "'=DEVICE()");
  for (const column of [1, 8, 9, 14, 15, 17, 18, 27, 28, 30, 31, 34]) {
    assert.equal(typeof row[column - 1], 'number');
  }
});

test('DNS shares token, byte limit, batch limit and fixed spreadsheet protections', function() {
  for (const [overrides, expected] of [
    [{ token: 'wrong' }, 'unauthorized'], [{ spreadsheetId: 'another' }, 'spreadsheet_mismatch'],
    [{ padding: '中'.repeat(45000) }, 'payload_too_large']
  ]) {
    const instance = harness();
    assert.equal(instance.post([dnsEvent()], { kind: 'dns', ...overrides }).error, expected);
    assert.equal(instance.state.openCount, 0);
  }
  for (const events of [[], Array.from({ length: 51 }, function() { return dnsEvent(); })]) {
    assert.equal(harness().post(events, { kind: 'dns' }).error, 'invalid_batch');
  }
  const events = Array.from({ length: 50 }, function(unused, index) {
    return dnsEvent({ eventId: index.toString(16).padStart(64, '0') });
  });
  const instance = harness({ maxRows: 2 });
  assert.equal(instance.post(events, { kind: 'dns' }).acceptedEventIds.length, 50);
  assert.equal(instance.dnsSheet.rows.length, 51);
  assert.equal(instance.dnsSheet.maxRows, 51);
});

test('overlapping DNS requests use the same lock and retry with idempotent ACK', function() {
  const instance = harness();
  let overlappingResult;
  instance.state.beforeWrite = function() { overlappingResult = instance.post([dnsEvent()], { kind: 'dns' }); };
  assert.equal(instance.post([dnsEvent()], { kind: 'dns' }).ok, true);
  assert.equal(overlappingResult.error, 'busy');
  assert.equal(instance.dnsSheet.rows.length, 2);
  assert.equal(instance.post([dnsEvent()], { kind: 'dns' }).ok, true);
  assert.equal(instance.writes.length, 1);
  assert.equal(instance.state.locked, false);
});
