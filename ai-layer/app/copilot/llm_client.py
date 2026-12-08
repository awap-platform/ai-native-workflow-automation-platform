"""Provider-agnostic OpenAI-compatible chat client (issue 434)."""

from __future__ import annotations

import os

import httpx

from app.copilot.prompts import wrap_user_input


class LlmClient:
    """Provider-agnostic OpenAI-compatible chat client; optional in every environment."""

    def __init__(
        self,
        base_url: str | None = None,
        api_key: str | None = None,
        timeout_seconds: float = 10.0,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        self.base_url = (base_url or os.getenv("AI_COPILOT_LLM_BASE_URL", "")).rstrip("/")
        self.api_key = api_key or os.getenv("AI_COPILOT_LLM_API_KEY", "")
        self.timeout_seconds = timeout_seconds
        self.transport = transport

    @property
    def configured(self) -> bool:
        return bool(self.base_url and self.api_key)

    async def complete(self, prompt: str, user_message: str, model: str) -> str | None:
        if not self.configured:
            return None
        payload = {
            "model": model,
            "temperature": 0.1,
            "max_tokens": 700,
            "messages": [
                {"role": "system", "content": prompt},
                {"role": "user", "content": wrap_user_input(user_message)},
            ],
        }
        headers = {"Authorization": f"Bearer {self.api_key}"}
        try:
            async with httpx.AsyncClient(
                timeout=self.timeout_seconds, transport=self.transport
            ) as client:
                response = await client.post(
                    f"{self.base_url}/chat/completions", json=payload, headers=headers
                )
            if response.status_code >= 400:
                return None
            content = response.json().get("choices", [{}])[0].get("message", {}).get("content")
            return content if isinstance(content, str) and content.strip() else None
        except Exception:
            return None
