# Google Workspace / Google Sheets Sync Setup ($0)

Drift stores every verified transcript locally on your device first. When **Google Workspace / Sheets Sync** is enabled in Drift **Settings**, the app automatically uploads verified transcripts as structured ledger rows according to your power and network toggles:

- **Power toggle:** Sync **only when plugged in** (default) OR allow syncing on battery reserve whenever internet is connected.
- **Network toggle:** **Wi-Fi only** (default) OR allow **Cellular / SIM data**.

## 60-Second Setup (No Server, $0 Cost)

1. Open [Google Sheets](https://sheets.new) and create a spreadsheet named **Drift Transcript Ledger**.
2. Click **Extensions → Apps Script** and paste this script:

```javascript
const SHARED_SECRET = "CHANGE_TO_YOUR_OPTIONAL_SECRET"; // Leave "" to skip secret check

function doPost(e) {
  const data = JSON.parse(e.postData.contents);
  if (SHARED_SECRET && data.secret !== SHARED_SECRET) {
    return ContentService.createTextOutput(JSON.stringify({ ok: false, error: "unauthorized" }))
      .setMimeType(ContentService.MimeType.JSON);
  }

  const sheet = SpreadsheetApp.getActiveSpreadsheet().getActiveSheet();
  if (sheet.getLastRow() === 0) {
    sheet.appendRow([
      "Date", "Time", "Recording ID", "Title", "Input Source",
      "Duration (s)", "Speech (s)", "Speakers", "Validation", "Transcript"
    ]);
  }

  sheet.appendRow([
    data.date || "",
    data.time || "",
    data.recordingId || "",
    data.title || "",
    data.inputSource || "",
    data.durationSec || 0,
    data.speechDurationSec || 0,
    data.speakers || "",
    data.validationSummary || "",
    data.transcript || ""
  ]);

  return ContentService.createTextOutput(JSON.stringify({ ok: true }))
    .setMimeType(ContentService.MimeType.JSON);
}
```

3. Click **Deploy → New deployment → Web app**:
   - **Execute as:** Me
   - **Who has access:** Anyone *(protected by your `SHARED_SECRET`)*
4. Copy the Web App URL (`https://script.google.com/macros/s/.../exec`) into Drift → **SETTINGS** → **Google Sheets Webhook URL**, enter the matching secret, and toggle **Google Workspace Sync** ON.
