# Google Workspace Hub Setup ($0 Forever)

Drift transcribes and summarizes your meetings **100% locally on your phone** (even on battery and cellular). When **Google Workspace Hub** is enabled in Drift **Settings**, the app automatically syncs every meeting to your Google Sheet & Google Drive whenever your sync conditions are met (default: Wi-Fi, on battery or charging).

## What Gets Built Automatically on Your Laptop ($0)
1. **`Meetings` tab:** Date, Time, Title, Tag, Participants, Executive Summary, Key Points, Decisions, Action Items, Link to formatted Google Doc, and Full Transcript *(updates existing rows cleanly if you rename a speaker or refresh a summary)*.
2. **`Action_Items` tab:** Date, Meeting, Tag, **Party / Owner**, **Action Item**, **Deadline**, **Due ISO**, and real **Done checkboxes** — filter by person or sort by due date in 1 click.
3. **`People` tab:** Auto-maintained directory of everyone you've met with, meeting count, last met date, latest meeting, and open action item count.
4. **`Drift Meetings/` Drive folder:** A formatted **Google Doc** for each meeting (Summary + Action Items table + Transcript) plus **`Drift_Master_Brief.md`** so Gemini in Google Workspace, Claude, or ChatGPT on your laptop can read all your meetings at once.

---

## 60-Second Setup (No Paid Server, $0 Cost)

> **Tip:** You don't even have to copy from GitHub — open **Drift → Settings → Google Workspace Hub** and tap **COPY SCRIPT** (or **SEND SCRIPT TO LAPTOP**) to get the exact script pre-filled with your secret.

1. On your laptop, open **[sheets.new](https://sheets.new)** and name the spreadsheet **Drift Field Hub**.
2. Click **Extensions → Apps Script**, replace the default code with the script from Drift (or copy it from [`GoogleWorkspaceSetup.kt`](../app/src/main/java/com/drift/recorder/sync/GoogleWorkspaceSetup.kt)), and click **Save**.
3. Click **Deploy → New deployment → Web app**:
   - **Execute as:** Me
   - **Who has access:** Anyone *(protected by your `SHARED_SECRET`)*
   - Approve the Google Sheets & Drive permission prompt for your own account.
4. Copy the Web App URL (`https://script.google.com/macros/s/.../exec`) into **Drift → Settings → Google Workspace Hub → Webhook URL**, enter the matching secret (if set), and tap **TEST CONNECTION**.
