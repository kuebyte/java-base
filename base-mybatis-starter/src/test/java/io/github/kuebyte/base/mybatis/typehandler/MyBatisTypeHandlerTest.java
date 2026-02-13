package io.github.kuebyte.base.mybatis.typehandler;

import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedTypes;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.postgresql.util.PGobject;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PostgreSQL JSONB 与 smallint[] 类型处理器单元测试（含无 @MappedTypes 全局冲突回归断言）。
 */
class MyBatisTypeHandlerTest {

    @Test
    void typeHandlersMustNotDeclareClassLevelMappedTypesToAvoidGlobalConflicts() {
        assertThat(GenericJsonbTypeHandler.class.getAnnotation(MappedTypes.class)).isNull();
        assertThat(RawJsonbStringTypeHandler.class.getAnnotation(MappedTypes.class)).isNull();
        assertThat(StringListJsonbTypeHandler.class.getAnnotation(MappedTypes.class)).isNull();
        assertThat(LongListJsonbTypeHandler.class.getAnnotation(MappedTypes.class)).isNull();
        assertThat(SmallIntArrayTypeHandler.class.getAnnotation(MappedTypes.class)).isNull();
    }

    @Test
    void smallIntArrayTypeHandlerShouldWriteReadAndRejectOutOfRange() throws Exception {
        SmallIntArrayTypeHandler handler = new SmallIntArrayTypeHandler();

        PreparedStatement ps = mock(PreparedStatement.class);
        Connection conn = mock(Connection.class);
        Array sqlArray = mock(Array.class);
        when(ps.getConnection()).thenReturn(conn);
        when(conn.createArrayOf(eq("int2"), any(Object[].class))).thenReturn(sqlArray);

        handler.setNonNullParameter(ps, 1, List.of(1, 2, 3), JdbcType.ARRAY);

        ArgumentCaptor<Object[]> captor = ArgumentCaptor.forClass(Object[].class);
        verify(conn).createArrayOf(eq("int2"), captor.capture());
        assertThat(captor.getValue()).containsExactly((short) 1, (short) 2, (short) 3);
        verify(ps).setArray(1, sqlArray);

        // 越界元素抛出 SQLException
        assertThatThrownBy(() -> handler.setNonNullParameter(ps, 1, List.of(40000), JdbcType.ARRAY))
                .isInstanceOf(SQLException.class);

        // JDBC Array 读路径
        ResultSet rs = mock(ResultSet.class);
        Array readArray = mock(Array.class);
        when(rs.getArray("target_audience")).thenReturn(readArray);
        when(readArray.getArray()).thenReturn(new Short[]{1, 2});
        assertThat(handler.getNullableResult(rs, "target_audience")).containsExactly(1, 2);
        verify(readArray).free();

        // PostgreSQL 文本字面量读路径
        ResultSet rsLiteral = mock(ResultSet.class);
        when(rsLiteral.getArray("target_audience")).thenReturn(null);
        when(rsLiteral.getObject("target_audience")).thenReturn("{1,3}");
        assertThat(handler.getNullableResult(rsLiteral, "target_audience")).containsExactly(1, 3);

        ResultSet rsEmpty = mock(ResultSet.class);
        when(rsEmpty.getArray("target_audience")).thenReturn(null);
        when(rsEmpty.getObject("target_audience")).thenReturn("{}");
        assertThat(handler.getNullableResult(rsEmpty, "target_audience")).isEmpty();
    }

    @Test
    void jsonbListAndRawStringTypeHandlersShouldRoundTripAccurately() throws Exception {
        // 1. LongListJsonbTypeHandler 兼容 64 位整数与字符串数字
        LongListJsonbTypeHandler longHandler = new LongListJsonbTypeHandler();
        PreparedStatement psLong = mock(PreparedStatement.class);
        longHandler.setNonNullParameter(psLong, 1, List.of(101L, 9007199254740993L), JdbcType.OTHER);

        ArgumentCaptor<PGobject> longCaptor = ArgumentCaptor.forClass(PGobject.class);
        verify(psLong).setObject(eq(1), longCaptor.capture());
        assertThat(longCaptor.getValue().getType()).isEqualTo("jsonb");
        assertThat(longCaptor.getValue().getValue()).isEqualTo("[101,9007199254740993]");

        ResultSet rsLong = mock(ResultSet.class);
        PGobject storedLong = new PGobject();
        storedLong.setType("jsonb");
        storedLong.setValue("[101,\"9007199254740993\"]");
        when(rsLong.getObject("intent_tags")).thenReturn(storedLong);
        assertThat(longHandler.getNullableResult(rsLong, "intent_tags"))
                .containsExactly(101L, 9007199254740993L);

        // 2. StringListJsonbTypeHandler
        StringListJsonbTypeHandler strHandler = new StringListJsonbTypeHandler();
        PreparedStatement psStr = mock(PreparedStatement.class);
        strHandler.setNonNullParameter(psStr, 1, List.of("https://cdn.example.com/1.png"), JdbcType.OTHER);

        ArgumentCaptor<PGobject> strCaptor = ArgumentCaptor.forClass(PGobject.class);
        verify(psStr).setObject(eq(1), strCaptor.capture());
        ResultSet rsStr = mock(ResultSet.class);
        when(rsStr.getObject("images")).thenReturn(strCaptor.getValue());
        assertThat(strHandler.getNullableResult(rsStr, "images"))
                .containsExactly("https://cdn.example.com/1.png");

        // 3. RawJsonbStringTypeHandler（Outbox payload 直写）
        RawJsonbStringTypeHandler rawHandler = new RawJsonbStringTypeHandler();
        PreparedStatement psRaw = mock(PreparedStatement.class);
        String rawJson = "{\"item_id\":9007199254740993,\"event\":\"PUBLISHED\"}";
        rawHandler.setNonNullParameter(psRaw, 1, rawJson, JdbcType.OTHER);

        ArgumentCaptor<PGobject> rawCaptor = ArgumentCaptor.forClass(PGobject.class);
        verify(psRaw).setObject(eq(1), rawCaptor.capture());
        assertThat(rawCaptor.getValue().getType()).isEqualTo("jsonb");
        assertThat(rawCaptor.getValue().getValue()).isEqualTo(rawJson);

        ResultSet rsRaw = mock(ResultSet.class);
        when(rsRaw.getObject("payload")).thenReturn(rawCaptor.getValue());
        assertThat(rawHandler.getNullableResult(rsRaw, "payload")).isEqualTo(rawJson);

        // 4. GenericJsonbTypeHandler
        @SuppressWarnings("unchecked")
        GenericJsonbTypeHandler<Map<String, Object>> mapHandler =
                new GenericJsonbTypeHandler<>((Class<Map<String, Object>>) (Class<?>) Map.class);
        ResultSet rsMap = mock(ResultSet.class);
        PGobject pgMap = new PGobject();
        pgMap.setType("jsonb");
        pgMap.setValue("{\"status\":\"published\",\"retry\":2}");
        when(rsMap.getObject("detail")).thenReturn(pgMap);
        assertThat(mapHandler.getNullableResult(rsMap, "detail"))
                .containsEntry("status", "published")
                .containsEntry("retry", 2);
    }
}
