-- Retention görevi bitmiş işleri updated_at'e göre tarar; bu indeks olmadan her
-- çalıştırmada tüm tablo okunur.
CREATE INDEX idx_jobs_finished
    ON jobs (updated_at)
    WHERE status IN ('COMPLETED', 'DEAD', 'CANCELLED');
