Editing shared documents and spreadsheets in Android apps, including Google Docs and Sheets, or preparing a new deliverable.

Confirm the intended destination (editing an existing shared doc, creating a new doc, or exporting a local file) before starting, and preserve the original link when editing in place. Confirm the account, file, tab and a distinctive heading or cell before changing anything. Deep links can land on a different tab. Check comments, collaborators' changes, links and images. Prefer a small edit. Before broad replacement verify a recoverable copy or version history. Recheck the target after switching apps.

Make one change per checkpoint. Wait for the expected state, verify, tap Done, check for saved changes and reopen. If timeLeft() is low, finish verification and start a new program. Omit seconds ordinarily. A timeout may leave edits in place. Inspect before retrying. Save any reusable lesson in a separate program.

Check guideInfo("documents-and-spreadsheets").revision before rereading. Use guide("documents-and-spreadsheets", {section:"Docs"}) or the Sheets section. When capabilities().scratch, save small verified checkpoints like scratch.put("progress", {tab, row}) and recheck scratch.get("progress") against the live document on return. scratch.keys() lists them. scratch.remove("progress") drops a completed checkpoint.

Docs
- For plain editable selections use ui.setText(field, text, {mode:"selection",verify:"exact"}). When the editor needs rich text, focus the exact range and try ui.paste({text:"Example", html:"<b>Example</b>"}). Apps may take only plain text. The clipboard is shared and restoration is best effort. Verify visually before continuing.
- Change the selected passage in place. Selecting everything can destroy comments, images and anchors. Check formatting on ordinary text near the start, middle and end, especially after a link. An underline at the cursor doesn't tell you whether the whole tab is underlined. Correct only affected ranges and preserve intentional links.
- For tables, keep one field per cell (separate columns for Item, Qty, Unit, Subtotal — never collapse columns into one cell to avoid mobile wrapping). After reopening, verify table dimensions, values, comments, and surrounding content.
- For photos, confirm the file and insertion point, use Insert → Image and select the file in the picker. Verify the image, order, caption and size visually after reopening. A placeholder in the text alone proves little. Avoid clipboard transfers. If the picker can't reach the image, explain the limitation.

Sheets
- Check the workbook, sheet, anchor cell and entire destination rectangle. For individually editable cells, enter values separately in the formula field or use a workbook import when appropriate. Keep text that resembles a formula literal.
- For a display table in an empty rectangle, select the anchor and tap the formula field. Try a small array such as ={"Item","Qty";"Example",2} with ui.type(ui.wait(e => e.edit), formula, true). One formula fills the range. Only the anchor is directly editable. Check for spill errors.
- In this example commas separate columns and semicolons separate rows. Test the workbook locale first. Decimal-comma locales may use backslashes between columns. Give each row equal width, double quotes inside quoted strings, and leave only verified numbers unquoted. Don't split an existing formula on punctuation inside text. Check the first and last cells, totals, number formats and whether links actually work.

For a new file, if capabilities().linux is "READY", read guide("linux") and consider Python, openpyxl, Pandoc or PDF tools. Inspect the rendered result. With phone control and copy available, deliver it to Download. An import can change formatting, comments, permissions or identity. Never silently substitute a new file for an in-place edit.
