FROM python:3.12-slim
WORKDIR /app
RUN pip install --no-cache-dir tzdata
COPY main.py .
ENV DATA_DIR=/data
ENV PYTHONUNBUFFERED=1
EXPOSE 8080
CMD ["python", "main.py"]
