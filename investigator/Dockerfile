FROM python:3.13-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY *.py ./
USER nobody
CMD ["sh", "-c", "uvicorn app:app --host '' --port ${PORT:-8090}"]
