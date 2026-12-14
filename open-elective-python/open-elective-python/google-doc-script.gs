// Google Doc: Extensions > Apps Script > paste > Deploy > New deployment > Web app (Execute as Me, Anyone)
const SECRET = '';   // same text as "Secret key" in the admin panel, or leave empty

function doPost(e) {
  const d = JSON.parse(e.postData.contents);
  if (SECRET && d.secret !== SECRET) return ContentService.createTextOutput('denied');
  if (d.test) return ContentService.createTextOutput('ok (test)');
  DocumentApp.getActiveDocument().getBody().appendParagraph(
    d.time + ' | ' + d.name + ' | ' + d.reg + ' | Year ' + d.year + ' | ' + d.department + ' | ' + d.subjectCode + ' - ' + d.subjectName);
  return ContentService.createTextOutput('ok');
}
