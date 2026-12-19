FROM python:3.12-slim
RUN pip install --no-cache-dir "pyatv>=0.16" "aiohttp>=3.9"
WORKDIR /app
COPY server.py .
ENV PYTHONUNBUFFERED=1
CMD ["python", "server.py"]
