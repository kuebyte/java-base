package io.github.kuebyte.base.mybatis.typehandler;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.postgresql.util.PGobject;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * PostgreSQL {@code jsonb} 原始 JSON 字符串类型处理器（无类级 {@code @MappedTypes} 冲突）。
 * <p>
 * 典型用途：Outbox 表 {@code payload}、审计日志 {@code detail} 等已序列化为 JSON 文本的列，
 * 绑定后可直接通过 MyBatis-Plus {@code BaseMapper.insert/update} 写入 PG {@code jsonb} 列而无需手写 {@code CAST(? AS jsonb)}。
 */
public class RawJsonbStringTypeHandler extends BaseTypeHandler<String> {

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, String parameter, JdbcType jdbcType)
            throws SQLException {
        PGobject pgObject = new PGobject();
        pgObject.setType("jsonb");
        pgObject.setValue(parameter);
        ps.setObject(i, pgObject);
    }

    @Override
    public String getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return unwrap(rs.getObject(columnName));
    }

    @Override
    public String getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return unwrap(rs.getObject(columnIndex));
    }

    @Override
    public String getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return unwrap(cs.getObject(columnIndex));
    }

    private static String unwrap(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof PGobject pgObject) {
            return pgObject.getValue();
        }
        return raw.toString();
    }
}
