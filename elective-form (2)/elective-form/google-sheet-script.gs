// Google Sheet: Extensions > Apps Script > paste > Deploy > New deployment > Web app (Execute as Me, Anyone)
const SECRET = '';   // same text as "Secret key" in the admin panel, or leave empty
const HEAD = ['Time', 'Name', 'Register No', 'Year', 'Department', 'Subject Code', 'Subject Name'];

function doPost(e) {
  const lock = LockService.getScriptLock();
  lock.waitLock(30000);
  try {
    const d = JSON.parse(e.postData.contents);
    if (SECRET && d.secret !== SECRET) return ContentService.createTextOutput('denied');
    if (d.test) return ContentService.createTextOutput('ok (test)');
    const ss = SpreadsheetApp.getActiveSpreadsheet();
    const all = tab(ss, 'All');
    if (all.createTextFinder(d.reg).matchEntireCell(true).findNext()) return ContentService.createTextOutput('ok (already stored)');
    const row = [d.time, d.name, d.reg, d.year, d.department, d.subjectCode, d.subjectName];
    [all, tab(ss, 'Dept - ' + d.department), tab(ss, 'Topic - ' + d.subjectCode)].forEach(function (s) { s.appendRow(row); });
    return ContentService.createTextOutput('ok');
  } finally {
    lock.releaseLock();
  }
}

function tab(ss, name) {
  name = name.replace(/[^A-Za-z0-9 _-]/g, ' ').substring(0, 99);
  let s = ss.getSheetByName(name);
  if (!s) {
    s = ss.insertSheet(name);
    s.getRange('C:C').setNumberFormat('@');   // keep register numbers as text
    s.appendRow(HEAD);
    s.setFrozenRows(1);
  }
  return s;
}
