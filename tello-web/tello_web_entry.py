"""Ponto de entrada ASGI isolado para uvicorn (`uvicorn tello_web_entry:app`)."""
from backend.server import app

__all__ = ["app"]
