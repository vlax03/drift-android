package com.drift.recorder.sync

/**
 * Generates a ready-to-paste, $0 Google Apps Script that turns any Google Sheet + Drive
 * into a self-updating Drift Workspace Hub (Meetings tab, Action_Items tab with checkboxes,
 * People tab, per-meeting Google Docs, and a Drift_Master_Brief.md index for AI tools).
 */
object GoogleWorkspaceSetup {

    fun buildAppsScript(secret: String = ""): String {
        val escapedSecret = secret.trim()
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        return """
const SHARED_SECRET = "$escapedSecret"; // Must match the Secret in Drift Settings (leave "" to disable)
const CREATE_GOOGLE_DOCS = true;        // Saves a formatted Google Doc per meeting in "Drift Meetings/"
const FOLDER_NAME = "Drift Meetings";

function doPost(e) {
  try {
    const data = JSON.parse(e.postData.contents);
    if (SHARED_SECRET && data.secret !== SHARED_SECRET) {
      return jsonOut({ ok: false, error: "unauthorized" });
    }

    const ss = SpreadsheetApp.getActiveSpreadsheet();
    if (data.action === "ping") {
      return jsonOut({
        ok: true,
        mode: "ping",
        spreadsheetName: ss.getName(),
        spreadsheetUrl: ss.getUrl()
      });
    }

    const docUrl = CREATE_GOOGLE_DOCS ? upsertMeetingDoc(data) : "";
    upsertMeetingRow(ss, data, docUrl);
    replaceActionItemRows(ss, data);
    rebuildPeopleTab(ss);
    if (CREATE_GOOGLE_DOCS) {
      updateMasterBrief(ss);
    }

    return jsonOut({ ok: true, docUrl: docUrl });
  } catch (err) {
    return jsonOut({ ok: false, error: String(err) });
  }
}

function getOrCreateSheet(ss, name, headers) {
  let sheet = ss.getSheetByName(name);
  if (!sheet) {
    sheet = ss.insertSheet(name);
  }
  if (sheet.getLastRow() === 0) {
    sheet.appendRow(headers);
    sheet.setFrozenRows(1);
    sheet.getRange(1, 1, 1, headers.length).setFontWeight("bold");
  }
  return sheet;
}

function upsertMeetingRow(ss, data, docUrl) {
  const sheet = getOrCreateSheet(ss, "Meetings", [
    "Date", "Time", "Recording ID", "Title", "Tag", "Participants",
    "Summary", "Key Points", "Decisions", "Action Items", "Doc Link",
    "Duration (s)", "Input Source", "Transcript"
  ]);

  const keyPoints = (data.keyPoints || []).map(p => "• " + p).join("\n");
  const decisions = (data.decisions || []).map(d => "• " + d).join("\n");
  const actionsText = (data.actionItems || []).map(a => {
    const due = a.deadline ? " [" + a.deadline + "]" : "";
    const box = a.completed ? "[x] " : "[ ] ";
    return box + a.owner + ": " + a.task + due;
  }).join("\n");

  const row = [
    data.date || "",
    data.time || "",
    data.recordingId || "",
    data.title || "",
    data.tag || "",
    data.participants || data.speakers || "",
    data.summaryOverview || "",
    keyPoints,
    decisions,
    actionsText,
    docUrl || "",
    data.durationSec || 0,
    data.inputSource || "",
    data.transcript || ""
  ];

  const lastRow = sheet.getLastRow();
  if (lastRow >= 2 && data.recordingId) {
    const ids = sheet.getRange(2, 3, lastRow - 1, 1).getValues();
    for (let i = 0; i < ids.length; i++) {
      if (String(ids[i][0]) === String(data.recordingId)) {
        sheet.getRange(i + 2, 1, 1, row.length).setValues([row]);
        return;
      }
    }
  }
  sheet.appendRow(row);
}

function replaceActionItemRows(ss, data) {
  const sheet = getOrCreateSheet(ss, "Action_Items", [
    "Date", "Recording ID", "Meeting", "Tag",
    "Party / Owner", "Action Item", "Deadline", "Due ISO", "Done"
  ]);

  const lastRow = sheet.getLastRow();
  if (lastRow >= 2 && data.recordingId) {
    const ids = sheet.getRange(2, 2, lastRow - 1, 1).getValues();
    for (let i = ids.length - 1; i >= 0; i--) {
      if (String(ids[i][0]) === String(data.recordingId)) {
        sheet.deleteRow(i + 2);
      }
    }
  }

  const items = data.actionItems || [];
  if (items.length === 0) return;

  const startRow = sheet.getLastRow() + 1;
  const rows = items.map(a => [
    data.date || "",
    data.recordingId || "",
    data.title || "",
    data.tag || "",
    a.owner || "Unassigned",
    a.task || "",
    a.deadline || "",
    a.deadlineIso || "",
    Boolean(a.completed)
  ]);

  sheet.getRange(startRow, 1, rows.length, rows[0].length).setValues(rows);
  sheet.getRange(startRow, 9, rows.length, 1).insertCheckboxes();
}

function rebuildPeopleTab(ss) {
  const meetingsSheet = ss.getSheetByName("Meetings");
  if (!meetingsSheet || meetingsSheet.getLastRow() < 2) return;

  const peopleSheet = getOrCreateSheet(ss, "People", [
    "Person", "Meetings", "Last Met", "Latest Meeting", "Open Action Items"
  ]);

  const mRows = meetingsSheet.getRange(2, 1, meetingsSheet.getLastRow() - 1, 6).getValues();
  const actionSheet = ss.getSheetByName("Action_Items");
  const openCounts = {};
  if (actionSheet && actionSheet.getLastRow() >= 2) {
    const aRows = actionSheet.getRange(2, 5, actionSheet.getLastRow() - 1, 5).getValues();
    aRows.forEach(r => {
      const owner = String(r[0] || "").trim();
      const done = Boolean(r[4]);
      if (owner && !done) openCounts[owner] = (openCounts[owner] || 0) + 1;
    });
  }

  const peopleMap = {};
  mRows.forEach(r => {
    const date = String(r[0] || "");
    const title = String(r[3] || "");
    const participants = String(r[5] || "").split(",").map(s => s.trim()).filter(Boolean);
    participants.forEach(p => {
      if (!peopleMap[p]) {
        peopleMap[p] = { count: 0, lastDate: "", latestTitle: "" };
      }
      peopleMap[p].count += 1;
      if (date >= peopleMap[p].lastDate) {
        peopleMap[p].lastDate = date;
        peopleMap[p].latestTitle = title;
      }
    });
  });

  if (peopleSheet.getLastRow() >= 2) {
    peopleSheet.getRange(2, 1, peopleSheet.getLastRow() - 1, 5).clearContent();
  }
  const out = Object.keys(peopleMap).sort().map(name => [
    name,
    peopleMap[name].count,
    peopleMap[name].lastDate,
    peopleMap[name].latestTitle,
    openCounts[name] || 0
  ]);
  if (out.length > 0) {
    peopleSheet.getRange(2, 1, out.length, 5).setValues(out);
  }
}

function getOrCreateFolder(name) {
  const it = DriveApp.getFoldersByName(name);
  return it.hasNext() ? it.next() : DriveApp.createFolder(name);
}

function upsertMeetingDoc(data) {
  const folder = getOrCreateFolder(FOLDER_NAME);
  const safeTitle = ((data.date || "Meeting") + " - " + (data.title || "Untitled")).slice(0, 120);
  let doc;
  const existing = folder.getFilesByName(safeTitle);
  if (existing.hasNext()) {
    doc = DocumentApp.openById(existing.next().getId());
    doc.getBody().clear();
  } else {
    doc = DocumentApp.create(safeTitle);
    const file = DriveApp.getFileById(doc.getId());
    folder.addFile(file);
    DriveApp.getRootFolder().removeFile(file);
  }

  const body = doc.getBody();
  body.appendParagraph(data.title || "Meeting Summary").setHeading(DocumentApp.ParagraphHeading.HEADING1);
  body.appendParagraph(
    "Date: " + (data.date || "") + " " + (data.time || "") +
    (data.tag ? "  |  Tag: " + data.tag : "") +
    (data.participants ? "  |  Participants: " + data.participants : "")
  );

  if (data.summaryOverview) {
    body.appendParagraph("Overview").setHeading(DocumentApp.ParagraphHeading.HEADING2);
    body.appendParagraph(data.summaryOverview);
  }

  if (data.keyPoints && data.keyPoints.length > 0) {
    body.appendParagraph("Key Discussion Points").setHeading(DocumentApp.ParagraphHeading.HEADING2);
    data.keyPoints.forEach(p => body.appendListItem(p));
  }

  if (data.decisions && data.decisions.length > 0) {
    body.appendParagraph("Decisions").setHeading(DocumentApp.ParagraphHeading.HEADING2);
    data.decisions.forEach(d => body.appendListItem(d));
  }

  if (data.actionItems && data.actionItems.length > 0) {
    body.appendParagraph("Action Items & Deadlines").setHeading(DocumentApp.ParagraphHeading.HEADING2);
    const table = [["Party / Owner", "Action Item", "Deadline", "Status"]];
    data.actionItems.forEach(a => {
      table.push([a.owner || "", a.task || "", a.deadline || "—", a.completed ? "Done" : "Open"]);
    });
    body.appendTable(table);
  }

  if (data.transcript) {
    body.appendParagraph("Full Transcript").setHeading(DocumentApp.ParagraphHeading.HEADING2);
    body.appendParagraph(data.transcript);
  }

  doc.saveAndClose();
  return doc.getUrl();
}

function updateMasterBrief(ss) {
  const sheet = ss.getSheetByName("Meetings");
  if (!sheet || sheet.getLastRow() < 2) return;
  const rows = sheet.getRange(2, 1, sheet.getLastRow() - 1, 10).getValues();
  const lines = ["# Drift Field Meetings Brief", ""];
  rows.slice().reverse().slice(0, 100).forEach(r => {
    lines.push("## " + r[0] + " — " + r[3] + (r[4] ? " [" + r[4] + "]" : ""));
    if (r[5]) lines.push("**Participants:** " + r[5]);
    if (r[6]) lines.push("**Summary:** " + r[6]);
    if (r[8]) lines.push("**Decisions:**\n" + r[8]);
    if (r[9]) lines.push("**Action Items:**\n" + r[9]);
    lines.push("");
  });

  const folder = getOrCreateFolder(FOLDER_NAME);
  const name = "Drift_Master_Brief.md";
  const content = lines.join("\n");
  const existing = folder.getFilesByName(name);
  if (existing.hasNext()) {
    existing.next().setContent(content);
  } else {
    folder.createFile(name, content, MimeType.PLAIN_TEXT);
  }
}

function jsonOut(obj) {
  return ContentService.createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
        """.trimIndent()
    }
}
