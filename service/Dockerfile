FROM python:3.13-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY grosscam ./grosscam
ENV PORT=8080
CMD exec uvicorn grosscam.app:app --host 0.0.0.0 --port ${PORT}
