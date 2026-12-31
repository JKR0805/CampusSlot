FROM python:3.12-slim

WORKDIR /app

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

COPY --from=ghcr.io/astral-sh/uv:0.5.14 /uv /usr/local/bin/uv

COPY pyproject.toml ./
RUN uv pip install --system --no-cache "fastapi>=0.115.0" "uvicorn[standard]>=0.32.0" "pydantic>=2.9.0" "tzdata>=2024.1" "httpx>=0.27.0"

COPY app ./app

RUN adduser --disabled-password --gecos "" appuser
USER appuser

EXPOSE 8000

CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000"]
