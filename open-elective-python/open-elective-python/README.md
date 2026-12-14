# Open Elective Willing Form (Python)

Single-file Python web app. No pip packages, no libraries. Needs only Python 3.8 or newer.

## Run
    python main.py            (Windows: double-click run.bat)

- Student form : http://localhost:8080/
- Admin panel  : http://localhost:8080/admin   (default password: admin123, change it in Form Settings)

Optional environment variables: PORT (default 8080), DATA_DIR (default ./data), ADMIN_PASSWORD (first run only), TZ_ID (default Asia/Kolkata).

## How the limits work
Admin > Subjects & Limits has one box per subject per department.
- Students see ONLY what you set here: a department appears on the form only after at least one subject has a limit for it, and a subject appears only for the departments where you typed a limit. Nothing is pre-filled, so set the limits first.
- Number in the box = maximum students of that department for that subject.
- When the count reaches the number, that subject is disabled (shown "Full") for that department only. Other departments are not affected.
- Empty box or 0 = the subject is hidden for that department.
- The check is done again on the server at submit time, so two students cannot take the last seat together.
- One register number can submit only once. Deleting a response in Admin > Responses frees the seat.

## Admin panel
Responses (search, filter, delete, CSV download), Subjects & Limits (add / edit / delete), Departments (add / rename / delete), Form Settings (title, college name, every question label, button text, messages, open/close, password).

## Reports and storage link
- Admin > Dept / Topic Reports: every department with its students, and every subject (topic) with its students. Each block has its own CSV download (opens in Excel). The "Download everything" button gives all responses.
- Admin > Storage Link: paste a link and every response is ALSO sent there automatically (plus all older responses). If the link is down, responses wait and are retried every 15 seconds. Buttons: Send test, Send pending now, Re-send all.
- A Word/Excel file link by itself cannot receive data. Use a Google Sheet or Google Doc web app (scripts: google-sheet-script.gs, google-doc-script.gs; steps are shown on the Storage Link page) or a Power Automate HTTP URL. The Google Sheet script creates a tab per department and a tab per topic automatically.
- One register number can submit only once (spaces and capital/small letters are ignored).

## Share link
Admin > Share Form gives a link like http://your-address/f/ab12cd34ef56 that opens ONLY the form (the admin panel always needs the password). Buttons: Copy link, WhatsApp, email. Set the Public address there (the college PC's network address such as http://192.168.1.10:8080, or your hosted website address). "Generate a new link" kills the old link. Tick "Open the form only through this share link" to make the plain address stop working. "View form" in the admin menu opens the share link.

## Data
Everything is saved in the data folder (config.properties, departments.tsv, subjects.tsv, responses.tsv). Back this folder up. Put logo.png inside it to show the college logo on the form.

## Hosting
GitHub Pages cannot run Python. Use a college PC / server (run the command above), or a host that supports Docker (Render, Railway, Fly.io) with the included Dockerfile. Attach a persistent disk/volume at /data, otherwise responses are lost when the host restarts.
