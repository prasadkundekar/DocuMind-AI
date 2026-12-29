FROM python:3.12-slim
WORKDIR /srv
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt && useradd --system --uid 10001 app
COPY app ./app
USER app
EXPOSE 8000
HEALTHCHECK --interval=10s CMD ["python","-c","import urllib.request;urllib.request.urlopen('http://127.0.0.1:8000/health/live')"]
CMD ["uvicorn","app.main:app","--host","0.0.0.0","--port","8000"]
