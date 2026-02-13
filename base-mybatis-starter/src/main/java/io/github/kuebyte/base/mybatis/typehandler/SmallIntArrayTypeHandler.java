package io.github.kuebyte.base.mybatis.typehandler;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;

import java.sql.Array;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * PostgreSQL {@code smallint[]}（{@code int2[]}）数组类型处理器（不声明类级 {@code @MappedTypes(List.class)}，
 * 避免与其他集合处理器在全局注册表中发生冲突）。
 * <p>
 * 典型用途：业务表的 {@code SMALLINT[]} 枚举或标签数组列，通过实体字段
 * {@code @TableField(typeHandler = SmallIntArrayTypeHandler.class)} 显式绑定。
 */
public class SmallIntArrayTypeHandler extends BaseTypeHandler<List<Integer>> {

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, List<Integer> parameter, JdbcType jdbcType)
            throws SQLException {
        Short[] elements = new Short[parameter.size()];
        for (int idx = 0; idx < parameter.size(); idx++) {
            Integer val = parameter.get(idx);
            if (val != null && (val < Short.MIN_VALUE || val > Short.MAX_VALUE)) {
                throw new SQLException("smallint[] 元素越界: " + val);
            }
            elements[idx] = (val == null) ? null : val.shortValue();
        }
        Array sqlArray = ps.getConnection().createArrayOf("int2", elements);
        ps.setArray(i, sqlArray);
    }

    @Override
    public List<Integer> getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return readArray(rs.getArray(columnName), rs.getObject(columnName));
    }

    @Override
    public List<Integer> getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return readArray(rs.getArray(columnIndex), rs.getObject(columnIndex));
    }

    @Override
    public List<Integer> getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return readArray(cs.getArray(columnIndex), cs.getObject(columnIndex));
    }

    private List<Integer> readArray(Array sqlArray, Object fallbackObject) throws SQLException {
        if (sqlArray != null) {
            try {
                Object raw = sqlArray.getArray();
                return convertRawArray(raw);
            } finally {
                sqlArray.free();
            }
        }
        if (fallbackObject == null) {
            return null;
        }
        if (fallbackObject instanceof String text) {
            return parsePgArrayLiteral(text);
        }
        return convertRawArray(fallbackObject);
    }

    private List<Integer> convertRawArray(Object raw) throws SQLException {
        if (raw == null) {
            return null;
        }
        if (raw instanceof short[] arr) {
            List<Integer> list = new ArrayList<>(arr.length);
            for (short s : arr) {
                list.add((int) s);
            }
            return list;
        }
        if (raw instanceof int[] arr) {
            List<Integer> list = new ArrayList<>(arr.length);
            for (int v : arr) {
                list.add(v);
            }
            return list;
        }
        if (raw instanceof Object[] arr) {
            List<Integer> list = new ArrayList<>(arr.length);
            for (Object item : arr) {
                if (item == null) {
                    continue;
                }
                if (item instanceof Number number) {
                    list.add(number.intValue());
                } else {
                    list.add(Integer.parseInt(item.toString().trim()));
                }
            }
            return list;
        }
        throw new SQLException("无法将 PostgreSQL smallint[] 结果转换为 List<Integer>: " + raw.getClass().getName());
    }

    /**
     * 兼容部分驱动或测试场景直接返回 PostgreSQL 数组文本字面量（如 "{1,2}" 或 "{}"）。
     */
    private List<Integer> parsePgArrayLiteral(String literal) throws SQLException {
        String trimmed = literal.trim();
        if (trimmed.isEmpty() || "{}".equals(trimmed)) {
            return Collections.emptyList();
        }
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        if (trimmed.isEmpty()) {
            return Collections.emptyList();
        }
        String[] parts = trimmed.split(",");
        List<Integer> result = new ArrayList<>(parts.length);
        for (String part : parts) {
            String token = part.trim();
            if (token.isEmpty() || "NULL".equalsIgnoreCase(token)) {
                continue;
            }
            try {
                result.add(Integer.parseInt(token));
            } catch (NumberFormatException ex) {
                throw new SQLException("解析 PostgreSQL smallint[] 字面量失败: " + literal, ex);
            }
        }
        return result;
    }
}
