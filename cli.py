"""Entry point - run with: uvicorn cli:app --reload"""
import sys
import os

# Ensure project root is on path
sys.path.insert(0, os.path.dirname(__file__))

from ui.app import app  # noqa: F401 - re-exported for uvicorn

if __name__ == "__main__":
    import uvicorn
    uvicorn.run("cli:app", host="127.0.0.1", port=8000, reload=True)
