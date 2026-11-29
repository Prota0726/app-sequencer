const SPREADSHEET_ID = '1M5SnnZIulAPbIFZAgjQeqFYX6S4NYA6-blcEpq5TlM0';
const SHEET_NAME = 'APP使用紀錄';
const TOKEN_PROPERTY = 'INGEST_TOKEN';
const TIME_ZONE = 'Asia/Taipei';
const MAX_BODY_BYTES = 128 * 1024;
const MAX_BATCH_SIZE = 50;
const HEADERS = [
  '發生時間', 'App 名稱', '套件名稱', '來源', '排程時間', '步驟', '結果',
  '錯誤訊息', '裝置', '執行 ID', '事件 ID', '上傳時間', '原始時間戳（毫秒）'
];
const DNS_SHEET_NAME = 'DNS紀錄';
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
const DNS_TEXT_LIMITS = {
  appName: 512, packageName: 255, queryStr: 1024, flag: 64, resolver: 2048,
  typeName: 256, blockLists: 8192, serverIP: 2048, proxyId: 256, relayIP: 2048,
  response: 32768, status: 128, responseIps: 16384, resolverId: 1024, msg: 8192,
  region: 128, blockedTarget: 2048, blockedReason: 4096
};
const DNS_BOOLEAN_FIELDS = ['isBlocked', 'upstreamBlock', 'isCached', 'dnssecOk', 'dnssecValid', 'isEch'];
const DNS_INTEGER_FIELDS = ['id', 'uid', 'time', 'latency', 'ttl', 'responseTime', 'dnsType'];

function setup() {
  const lock = LockService.getScriptLock();
  if (!lock.tryLock(10000)) {
    throw new Error('busy');
  }
  try {
    const spreadsheet = SpreadsheetApp.openById(SPREADSHEET_ID);
    const sheet = spreadsheet.getSheetByName(SHEET_NAME) || spreadsheet.insertSheet(SHEET_NAME);
    if (sheet.getMaxColumns() < HEADERS.length) {
      sheet.insertColumnsAfter(sheet.getMaxColumns(), HEADERS.length - sheet.getMaxColumns());
    }
    if (sheet.getMaxRows() < 2) {
      sheet.insertRowsAfter(sheet.getMaxRows(), 2 - sheet.getMaxRows());
    }
    if (sheet.getLastRow() === 0) {
      sheet.getRange(1, 1, 1, HEADERS.length).setValues([HEADERS.slice()]);
    } else {
      assertHeaders_(sheet);
    }
    sheet.getRange(1, 1, 1, HEADERS.length)
      .setBackground('#e5e7eb').setFontColor('#111827').setFontWeight('bold');
    sheet.setFrozenRows(1);
    sheet.setRowHeight(1, 32);
    const widths = [190, 160, 280, 90, 190, 80, 150, 360, 220, 290, 290, 190, 190];
    widths.forEach(function(width, index) {
      sheet.setColumnWidth(index + 1, width);
    });
    sheet.getRange(2, 1, sheet.getMaxRows() - 1, 12).setNumberFormat('@');
    sheet.getRange(2, 13, sheet.getMaxRows() - 1, 1).setNumberFormat('0');
    if (!sheet.getFilter()) {
      sheet.getRange(1, 1, sheet.getMaxRows(), HEADERS.length).createFilter();
    }
    setupDnsSheet_(spreadsheet);
    const properties = PropertiesService.getScriptProperties();
    if (properties.getProperty(TOKEN_PROPERTY) === null) {
      properties.setProperty(TOKEN_PROPERTY, Utilities.getUuid() + Utilities.getUuid());
    }
    SpreadsheetApp.flush();
    return { ok: true, spreadsheetId: SPREADSHEET_ID, sheetName: SHEET_NAME, tokenProperty: TOKEN_PROPERTY };
  } finally {
    lock.releaseLock();
  }
}

function doGet() {
  return jsonResponse_({ ok: true, service: 'app-usage-ingest', features: ['app_usage', 'dns'] });
}

function doPost(request) {
  let lock = null;
  let acquired = false;
  try {
    const payload = parsePayload_(request);
    const expectedToken = PropertiesService.getScriptProperties().getProperty(TOKEN_PROPERTY);
    if (!expectedToken) {
      fail_('setup_required', false);
    }
    if (!tokensMatch_(payload.token, expectedToken)) {
      fail_('unauthorized', false);
    }
    if (payload.spreadsheetId !== SPREADSHEET_ID) {
      fail_('spreadsheet_mismatch', false);
    }
    if (!Array.isArray(payload.events) || payload.events.length < 1 || payload.events.length > MAX_BATCH_SIZE) {
      fail_('invalid_batch', false);
    }
    if (payload.kind !== undefined && payload.kind !== 'app_usage' && payload.kind !== 'dns') {
      fail_('invalid_kind', false);
    }
    const isDns = payload.kind === 'dns';
    const sheetName = isDns ? DNS_SHEET_NAME : SHEET_NAME;
    const headers = isDns ? DNS_HEADERS : HEADERS;
    const eventIdColumn = isDns ? 25 : 11;
    payload.events.forEach(isDns ? validateDnsEvent_ : validateEvent_);
    lock = LockService.getScriptLock();
    acquired = lock.tryLock(10000);
    if (!acquired) {
      fail_('busy', true);
    }
    const spreadsheet = SpreadsheetApp.openById(SPREADSHEET_ID);
    const sheet = spreadsheet.getSheetByName(sheetName);
    if (!sheet) {
      fail_('setup_required', false);
    }
    assertHeaders_(sheet, headers);
    const lastRow = sheet.getLastRow();
    const existingIds = new Set(lastRow > 1
      ? sheet.getRange(2, eventIdColumn, lastRow - 1, 1).getValues().map(function(row) { return String(row[0]); })
      : []);
    const acceptedIds = new Set();
    const rows = [];
    const uploadedAt = isDns ? taipeiSerial_(Date.now()) : formatTime_(Date.now());
    payload.events.forEach(function(event) {
      acceptedIds.add(event.eventId);
      if (!existingIds.has(event.eventId)) {
        rows.push(isDns ? dnsEventToRow_(event, uploadedAt) : eventToRow_(event, uploadedAt));
        existingIds.add(event.eventId);
      }
    });
    if (rows.length > 0) {
      const requiredRows = lastRow + rows.length;
      if (requiredRows > sheet.getMaxRows()) {
        sheet.insertRowsAfter(sheet.getMaxRows(), requiredRows - sheet.getMaxRows());
      }
      if (isDns) {
        formatDnsRows_(sheet, lastRow + 1, rows.length);
      } else {
        sheet.getRange(lastRow + 1, 1, rows.length, 12).setNumberFormat('@');
        sheet.getRange(lastRow + 1, 13, rows.length, 1).setNumberFormat('0');
      }
      sheet.getRange(lastRow + 1, 1, rows.length, headers.length).setValues(rows);
      SpreadsheetApp.flush();
    }
    return jsonResponse_({
      ok: true,
      spreadsheetId: SPREADSHEET_ID,
      sheetName: sheetName,
      acceptedEventIds: Array.from(acceptedIds)
    });
  } catch (error) {
    return jsonResponse_({
      ok: false,
      error: error.ingestCode || 'internal_error',
      retryable: error.ingestCode ? error.retryable : true
    });
  } finally {
    if (acquired) {
      lock.releaseLock();
    }
  }
}

function parsePayload_(request) {
  if (!request || !request.postData || typeof request.postData.contents !== 'string') {
    fail_('invalid_request', false);
  }
  const contents = request.postData.contents;
  if (contents.length > MAX_BODY_BYTES || Utilities.newBlob(contents).getBytes().length > MAX_BODY_BYTES) {
    fail_('payload_too_large', false);
  }
  let payload;
  try {
    payload = JSON.parse(contents);
  } catch (error) {
    fail_('invalid_json', false);
  }
  if (!isObject_(payload)) {
    fail_('invalid_request', false);
  }
  return payload;
}

function validateEvent_(event) {
  if (!isObject_(event)) {
    fail_('invalid_event', false);
  }
  validateId_(event.eventId);
  validateId_(event.runId);
  validateText_(event.appName, 128, false);
  validateText_(event.packageName, 255, false);
  validateText_(event.device, 256, false);
  validateText_(event.error, 2000, true);
  validateTimestamp_(event.occurredAt);
  if (event.scheduledAt !== null) {
    validateTimestamp_(event.scheduledAt);
  }
  if (event.source !== 'manual' && event.source !== 'scheduled') {
    fail_('invalid_event', false);
  }
  if (event.result !== 'launch_requested' && event.result !== 'launch_failed') {
    fail_('invalid_event', false);
  }
  if (!Number.isSafeInteger(event.stepCount) || event.stepCount < 1 || event.stepCount > 1000 ||
      !Number.isSafeInteger(event.stepIndex) || event.stepIndex < 1 || event.stepIndex > event.stepCount) {
    fail_('invalid_event', false);
  }
}

function validateId_(value) {
  if (typeof value !== 'string' || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(value)) {
    fail_('invalid_event', false);
  }
}

function validateText_(value, maxLength, allowEmpty) {
  if (typeof value !== 'string' || value.length > maxLength || value.indexOf('\u0000') !== -1 ||
      (!allowEmpty && value.trim().length === 0)) {
    fail_('invalid_event', false);
  }
}

function validateTimestamp_(value) {
  if (!Number.isSafeInteger(value) || value < 946684800000 || value >= 4102444800000) {
    fail_('invalid_event', false);
  }
}

function assertHeaders_(sheet, headers) {
  const expected = headers || HEADERS;
  if (sheet.getMaxColumns() < expected.length) {
    fail_('setup_required', false);
  }
  const actual = sheet.getRange(1, 1, 1, expected.length).getValues()[0];
  if (!expected.every(function(header, index) { return actual[index] === header; })) {
    fail_('header_mismatch', false);
  }
}

function setupDnsSheet_(spreadsheet) {
  const sheet = spreadsheet.getSheetByName(DNS_SHEET_NAME) || spreadsheet.insertSheet(DNS_SHEET_NAME);
  const lastRow = sheet.getLastRow();
  const oldColumns = sheet.getMaxColumns();
  const pendingHeaders = [];
  if (lastRow > 0) {
    assertHeaders_(sheet, DNS_BASE_HEADERS);
  }
  const firstColumn = lastRow === 0 ? 1 : DNS_BASE_HEADERS.length + 1;
  for (let column = firstColumn; column <= DNS_HEADERS.length; column += 1) {
    if (column > oldColumns) {
      pendingHeaders.push(column);
      continue;
    }
    const header = sheet.getRange(1, column, 1, 1).getValues()[0][0];
    if (header === DNS_HEADERS[column - 1]) {
      continue;
    }
    if (header !== '') {
      fail_('header_mismatch', false);
    }
    const range = sheet.getRange(1, column, Math.max(1, lastRow), 1);
    if (range.getValues().some(function(row) { return row[0] !== ''; }) ||
        range.getFormulas().some(function(row) { return row[0] !== ''; })) {
      fail_('dns_columns_not_empty', false);
    }
    pendingHeaders.push(column);
  }
  if (oldColumns < DNS_HEADERS.length) {
    sheet.insertColumnsAfter(oldColumns, DNS_HEADERS.length - oldColumns);
  }
  if (sheet.getMaxRows() < 2) {
    sheet.insertRowsAfter(sheet.getMaxRows(), 2 - sheet.getMaxRows());
  }
  pendingHeaders.forEach(function(column) {
    sheet.getRange(1, column, 1, 1).setValues([[DNS_HEADERS[column - 1]]])
      .setBackground('#e5e7eb').setFontColor('#111827').setFontWeight('bold');
    sheet.setColumnWidth(column, column === 25 || column === 26 ? 300 : 190);
  });
  if (lastRow === 0) {
    sheet.setFrozenRows(1);
    sheet.getRange(1, 1, sheet.getMaxRows(), DNS_HEADERS.length).createFilter();
  }
}

function validateDnsEvent_(event) {
  if (!isObject_(event) || typeof event.eventId !== 'string' || !/^[a-f0-9]{64}$/.test(event.eventId) ||
      typeof event.runId !== 'string' || !/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i.test(event.runId)) {
    fail_('invalid_event', false);
  }
  validateText_(event.device, 256, false);
  [event.windowStart, event.windowEnd, event.capturedAt].forEach(validateTimestamp_);
  if (event.windowStart > event.windowEnd || event.windowEnd > event.capturedAt || !isObject_(event.data)) {
    fail_('invalid_event', false);
  }
  const data = event.data;
  const fields = Object.keys(DNS_TEXT_LIMITS).concat(DNS_BOOLEAN_FIELDS, DNS_INTEGER_FIELDS);
  if (Object.keys(data).length !== fields.length ||
      !fields.every(function(field) { return Object.prototype.hasOwnProperty.call(data, field); })) {
    fail_('invalid_event', false);
  }
  Object.keys(DNS_TEXT_LIMITS).forEach(function(field) {
    validateText_(data[field], DNS_TEXT_LIMITS[field], true);
  });
  DNS_BOOLEAN_FIELDS.forEach(function(field) { validateDnsInteger_(data[field], 0, 1); });
  validateDnsInteger_(data.id, 0, Number.MAX_SAFE_INTEGER);
  ['uid', 'dnsType', 'latency', 'responseTime'].forEach(function(field) {
    validateDnsInteger_(data[field], -1, 2147483647);
  });
  validateDnsInteger_(data.ttl, 0, 4294967295);
  validateTimestamp_(data.time);
  if (data.time < event.windowStart || data.time >= event.windowEnd) {
    fail_('invalid_event', false);
  }
}

function validateDnsInteger_(value, minimum, maximum) {
  if (!Number.isSafeInteger(value) || value < minimum || value > maximum) {
    fail_('invalid_event', false);
  }
}

function dnsEventToRow_(event, uploadedAt) {
  const data = event.data;
  return [
    taipeiSerial_(data.time), data.appName, data.queryStr, data.typeName, data.responseIps,
    data.response, data.serverIP, data.latency, data.ttl, data.status, yesNo_(data.isCached),
    yesNo_(data.isBlocked), data.resolverId, data.dnsType, data.uid, data.packageName, data.id,
    data.time, data.blockLists, yesNo_(data.upstreamBlock), data.proxyId, data.relayIP, data.region,
    data.msg, event.eventId, event.runId, taipeiSerial_(event.windowStart), taipeiSerial_(event.windowEnd),
    event.device, taipeiSerial_(event.capturedAt), uploadedAt, data.flag, data.resolver, data.responseTime,
    yesNo_(data.dnssecOk), yesNo_(data.dnssecValid), data.blockedTarget, yesNo_(data.isEch), data.blockedReason
  ].map(function(value) { return typeof value === 'string' ? safeText_(value) : value; });
}

function formatDnsRows_(sheet, startRow, rowCount) {
  sheet.getRange(startRow, 1, rowCount, DNS_HEADERS.length).setNumberFormat('@');
  [8, 9, 14, 15, 17, 18, 34].forEach(function(column) {
    sheet.getRange(startRow, column, rowCount, 1).setNumberFormat('0');
  });
  [1, 27, 28, 30, 31].forEach(function(column) {
    sheet.getRange(startRow, column, rowCount, 1).setNumberFormat('yyyy-mm-dd hh:mm:ss.000');
  });
}

function taipeiSerial_(timestamp) {
  return timestamp / 86400000 + 25569 + 8 / 24;
}

function yesNo_(value) {
  return value === 1 ? '是' : '否';
}

function eventToRow_(event, uploadedAt) {
  return [
    formatTime_(event.occurredAt),
    safeText_(event.appName),
    safeText_(event.packageName),
    event.source === 'manual' ? '手動' : '排程',
    event.scheduledAt === null ? '' : formatTime_(event.scheduledAt),
    event.stepIndex + '/' + event.stepCount,
    event.result === 'launch_requested' ? '已送出啟動要求' : '啟動失敗',
    safeText_(event.error),
    safeText_(event.device),
    event.runId,
    event.eventId,
    uploadedAt,
    event.occurredAt
  ];
}

function safeText_(value) {
  return /^[\s]*[=+\-@]/.test(value) || /^[\t\r\n]/.test(value) ? "'" + value : value;
}

function formatTime_(timestamp) {
  return Utilities.formatDate(new Date(timestamp), TIME_ZONE, 'yyyy-MM-dd HH:mm:ss.SSS');
}

function tokensMatch_(actual, expected) {
  if (typeof actual !== 'string' || actual.length > 256 || typeof expected !== 'string' || expected.length > 256) {
    return false;
  }
  let difference = actual.length ^ expected.length;
  for (let index = 0; index < Math.max(actual.length, expected.length); index += 1) {
    difference |= (actual.charCodeAt(index) || 0) ^ (expected.charCodeAt(index) || 0);
  }
  return difference === 0;
}

function isObject_(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function fail_(code, retryable) {
  const error = new Error(code);
  error.ingestCode = code;
  error.retryable = retryable;
  throw error;
}

function jsonResponse_(body) {
  return ContentService.createTextOutput(JSON.stringify(body)).setMimeType(ContentService.MimeType.JSON);
}
