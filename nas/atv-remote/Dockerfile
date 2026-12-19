FROM python:3.12-slim
# srptools 2.x changed SRPClientSession's signature and breaks pyatv's PIN pairing: stay on 1.x.
RUN pip install --no-cache-dir "pyatv>=0.16" "aiohttp>=3.9" "srptools<2"
WORKDIR /app
COPY server.py .
ENV PYTHONUNBUFFERED=1
CMD ["python", "server.py"]
