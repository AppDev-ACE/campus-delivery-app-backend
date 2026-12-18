# campus-delivery-app-backend
Spring Boot backend for the campus delivery application

## Pickup reminders

The backend reminds the assigned agent after five minutes. At twelve minutes it releases the assignment and looks for a replacement. Agents can report a delay once per pickup window to add five minutes. A paid top-up restarts the window. If pickup stalls again, the order goes to support review.

The app shows these updates on the order and job screens. Background reminders use the existing Firebase sender configured by `FIREBASE_SERVICE_ACCOUNT_FILE`.
