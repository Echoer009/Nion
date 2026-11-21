FROM python:3.12-slim

WORKDIR /app

RUN pip install --no-cache-dir "fastapi>=0.115" "uvicorn>=0.30" "httpx>=0.27" "cryptography>=43" "python-multipart>=0.0.9"

COPY app.py .
COPY static ./static
# 安装脚本源在 agent/daemon/dist，deploy.sh 同步到构建上下文的 dist/
COPY dist ./dist

EXPOSE 8000

CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8000", "--proxy-headers", "--forwarded-allow-ips", "*"]
