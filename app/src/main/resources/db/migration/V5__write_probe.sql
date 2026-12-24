CREATE TABLE app_write_probe (
  site ENUM('onprem','eks') NOT NULL PRIMARY KEY,
  checked_at_utc DATETIME(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
