-- MySQL 容器首次启动时执行（docker-entrypoint-initdb.d）
-- 业务库的表由应用侧 Flyway 建；这里只保证库存在。

CREATE DATABASE IF NOT EXISTS online_hospital
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_unicode_ci;

-- XXL-Job 调度中心自己的库，与业务库隔离
CREATE DATABASE IF NOT EXISTS xxl_job
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_unicode_ci;
