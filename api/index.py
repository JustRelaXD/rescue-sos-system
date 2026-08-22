"""
Vercel serverless entry point.

Imports the existing Flask app from backend/sos_server.py —
no changes to the original code.  Vercel routes every incoming
request through this file; the Flask app handles all /api/* routes.
"""
from backend.sos_server import app  # noqa: F401
