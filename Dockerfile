FROM python:3.12-slim

WORKDIR /app

# System deps for PyMuPDF, tesseract, and OpenDataLoader (Java 17)
RUN apt-get update && \
    apt-get install -y --no-install-recommends gcc tesseract-ocr default-jre-headless && \
    rm -rf /var/lib/apt/lists/*

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY . .

# Ensure data dirs exist
RUN mkdir -p data/uploads data/cache

EXPOSE 8000

CMD ["python", "cli.py"]
