package tw.bsos.hsmsigning.db;

import java.sql.Connection;
import java.sql.SQLException;

import javax.sql.DataSource;

/** 兩家語法不同的地方（例如原子累加）用它分支，其餘 SQL 兩家共用。 */
public enum DbVendor {
    POSTGRESQL, SQLSERVER;

    public static DbVendor detect(DataSource dataSource) {
        try (Connection c = dataSource.getConnection()) {
            String name = c.getMetaData().getDatabaseProductName();
            if (name.contains("PostgreSQL")) return POSTGRESQL;
            if (name.contains("SQL Server")) return SQLSERVER;
            throw new IllegalStateException("不支援的資料庫：" + name);
        } catch (SQLException e) {
            throw new IllegalStateException("無法判斷資料庫種類", e);
        }
    }
}
