// ExcelUploadEngineService.java
package com.steg.lit.service;

import com.steg.lit.repository.ExcelUploadEngineRepository;  // 추가 의존성

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.*;
import java.sql.*;
import java.util.*;

/**
 * =====================================================================
 * [ExcelUploadEngineService]
 * 엑셀 업로드 처리에 필요한 비즈니스 로직을 담당합니다.
 *   - 엑셀 파일 파싱 및 셀 값 추출
 *   - 계층형 데이터 INSERT 및 UPSERT 처리
 *   - 배치 실행, 오류 추적 및 오류 리포트 생성
 *   - Pre-SQL, Post-SQL, Row-SQL 실행
 *   - JSON 파싱 및 직렬화
 *   - Base64 디코딩 및 문자열 처리
 * =====================================================================
 */
@Service
public class ExcelUploadEngineService {

    private static final Logger log = LoggerFactory.getLogger(ExcelUploadEngineService.class);
    private static final Logger sqlLog = LoggerFactory.getLogger("com.steg.sql");

    private static final int BATCH_SIZE = 5000;
    private static final String SQL_TEXT_CACHE_PREFIX = "_SQL_TEXT_";

    private final ExcelUploadEngineRepository repository;

    public ExcelUploadEngineService(ExcelUploadEngineRepository repository) {
        this.repository = repository;
    }

    private void cacheSqlText(Map<String, Object> psCache, String key, String sql) {
        if (psCache == null || key == null || sql == null) {
            return;
        }
        psCache.put(SQL_TEXT_CACHE_PREFIX + key, sql);
    }

    private String getCachedSqlText(Map<String, Object> psCache, String key) {
        if (psCache == null || key == null) {
            return null;
        }
        Object sql = psCache.get(SQL_TEXT_CACHE_PREFIX + key);
        return sql == null ? null : String.valueOf(sql);
    }

    private void logPreparedSql(String sql, List<?> params) {
        if (sql == null || sql.trim().isEmpty()) {
            return;
        }
        sqlLog.info(renderSql(sql.trim(), params));
    }

    private void logPlainSql(String sql) {
        if (sql == null || sql.trim().isEmpty()) {
            return;
        }
        sqlLog.info(sql.trim());
    }

    private String renderSql(String sql, List<?> params) {
        if (sql == null || params == null || params.isEmpty()) {
            return sql;
        }
        StringBuilder out = new StringBuilder(sql.length() + (params.size() * 16));
        int paramIndex = 0;
        for (int i = 0; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            if (ch == '?' && paramIndex < params.size()) {
                out.append(toSqlLiteral(params.get(paramIndex++)));
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    private String toSqlLiteral(Object value) {
        if (value == null) {
            return "NULL";
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        String text = String.valueOf(value)
                .replace("'", "''")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
        if (text.length() > 500) {
            text = text.substring(0, 500) + "...";
        }
        return "'" + text + "'";
    }

    // =====================================================================
    // 1. 엑셀 파일 파싱
    // =====================================================================

    /**
     * POI 버전에 관계없이 셀 타입을 문자열로 반환합니다.
     *
     * 셀 구현 클래스별로 getCellType 메서드를 캐싱합니다.
     * 일반 셀과 수식 평가에 쓰이는 셀은 구현 클래스가 다를 수 있습니다.
     * 예를 들어 XSSFCell과 수식 평가용 셀은 각각 다른 클래스입니다.
     * 한 클래스에서 가져온 메서드를 다른 클래스의 인스턴스에 호출하면
     * IllegalArgumentException이 발생해 셀을 BLANK로 잘못 처리할 수 있습니다.
     * 클래스별 캐시로 서로 다른 셀 구현의 메서드를 구분합니다.
     */
    private final java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Method>
        _cellTypeMethodCache = new java.util.concurrent.ConcurrentHashMap<>();

    public String getCellTypeStr(org.apache.poi.ss.usermodel.Cell cell) {
        try {
            String className = cell.getClass().getName();
            java.lang.reflect.Method m = _cellTypeMethodCache.computeIfAbsent(
                className, k -> {
                    try { return cell.getClass().getMethod("getCellType"); }
                    catch (Throwable e) { return null; }
                });
            if (m == null) return "BLANK";
            Object typeObj = m.invoke(cell);
            String raw = String.valueOf(typeObj);
            if ("NUMERIC".equals(raw)  || "0".equals(raw)) return "NUMERIC";
            if ("STRING".equals(raw)   || "1".equals(raw)) return "STRING";
            if ("FORMULA".equals(raw)  || "2".equals(raw)) return "FORMULA";
            if ("BLANK".equals(raw)    || "3".equals(raw)) return "BLANK";
            if ("BOOLEAN".equals(raw)  || "4".equals(raw)) return "BOOLEAN";
            if ("ERROR".equals(raw)    || "5".equals(raw)) return "ERROR";
            return "BLANK";
        } catch (Throwable e) { return "BLANK"; }
    }

    /**
     * 셀 값을 문자열로 반환합니다.
     *
     * 숫자 셀은 날짜 형식을 먼저 확인하고, 그 외에는 DataFormatter로 표시값을 읽습니다.
     * 수식 셀은 수식을 평가한 결과를 사용합니다.
     * 숫자 표시 형식에 색상 코드가 포함된 경우 표시값에서 제거합니다.
     * 예를 들어 [Red]0 형식에서 [Red] 접두사를 제거합니다.
     * 리치 텍스트 셀은 글자별 서식 없이 텍스트만 반환합니다.
     */
    public String getCellValue(org.apache.poi.ss.usermodel.Cell cell) {
        if (cell == null) return "";
        try {
            String typeStr = getCellTypeStr(cell);

            if ("STRING".equals(typeStr)) {
                // 리치 텍스트 셀에서 글자별 서식을 제외한 텍스트를 반환합니다.
                return cell.getStringCellValue();
            }

            if ("NUMERIC".equals(typeStr)) {
                if (org.apache.poi.ss.usermodel.DateUtil.isCellDateFormatted(cell)) {
                    return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(cell.getDateCellValue());
                }
                double dVal = cell.getNumericCellValue();
                // 사용자 지정 숫자 형식은 DataFormatter로 표시값을 읽습니다.
                // 표시값을 사용하기 어려우면 원래 숫자 값을 문자열로 반환합니다.
                try {
                    org.apache.poi.ss.usermodel.DataFormatter df =
                        new org.apache.poi.ss.usermodel.DataFormatter();
                    String formatted = df.formatCellValue(cell).trim();
                    if (!formatted.isEmpty() && !"0".equals(formatted)) {
                        // 표시값 앞의 색상 코드([Red], [Blue] 등)를 제거합니다.
                        formatted = formatted.replaceAll("^\\[.*?\\]", "").trim();
                        if (!formatted.isEmpty()) return formatted;
                    }
                } catch (Throwable ignore) {}
                if (dVal == (long) dVal) return String.format("%d", (long) dVal);
                return String.valueOf(dVal);
            }

            if ("BOOLEAN".equals(typeStr)) return String.valueOf(cell.getBooleanCellValue());

            if ("FORMULA".equals(typeStr)) {
                // FormulaEvaluator로 수식의 결과값을 계산합니다.
                try {
                    org.apache.poi.ss.usermodel.FormulaEvaluator evaluator =
                        cell.getSheet().getWorkbook().getCreationHelper().createFormulaEvaluator();
                    org.apache.poi.ss.usermodel.CellValue evaluated = evaluator.evaluate(cell);
                    if (evaluated == null) return "";
                    String evalType = String.valueOf(evaluated.getCellType());
                    if ("NUMERIC".equals(evalType) || "0".equals(evalType)) {
                        double v = evaluated.getNumberValue();
                        if (org.apache.poi.ss.usermodel.DateUtil.isCellDateFormatted(cell)) {
                            return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                                .format(org.apache.poi.ss.usermodel.DateUtil.getJavaDate(v));
                        }
                        return v == (long) v ? String.format("%d", (long) v) : String.valueOf(v);
                    }
                    if ("STRING".equals(evalType)  || "1".equals(evalType)) return evaluated.getStringValue();
                    if ("BOOLEAN".equals(evalType) || "4".equals(evalType)) return String.valueOf(evaluated.getBooleanValue());
                    // 다른 타입의 결과는 DataFormatter로 표시값을 읽습니다.
                    try {
                        org.apache.poi.ss.usermodel.DataFormatter df =
                            new org.apache.poi.ss.usermodel.DataFormatter();
                        String formatted = df.formatCellValue(cell, evaluator).trim();
                        if (!formatted.isEmpty()) return formatted;
                    } catch (Throwable ignore) {}
                    return "";
                } catch (Throwable evalEx) {
                    // 수식 평가가 실패하면 캐시된 결과값을 사용합니다.
                    try { return cell.getStringCellValue(); } catch (Throwable ig) {}
                    try {
                        double v = cell.getNumericCellValue();
                        return v == (long) v ? String.format("%d", (long) v) : String.valueOf(v);
                    } catch (Throwable ig) {}
                }
            }
        } catch (Exception e) { return ""; }
        return "";
    }

    public org.apache.poi.ss.usermodel.Workbook createWorkbook(byte[] fileBytes) throws Exception {
        java.io.ByteArrayInputStream bis = new java.io.ByteArrayInputStream(fileBytes);
        try {
            return org.apache.poi.ss.usermodel.WorkbookFactory.create(bis);
        } catch (Throwable e) {
            throw new Exception("엑셀 파일을 열 수 없습니다: " + e.getMessage());
        }
    }

    public org.apache.poi.ss.usermodel.Workbook createNewXlsxWorkbook() throws Exception {
        try { return new org.apache.poi.xssf.usermodel.XSSFWorkbook(); }
        catch (Throwable e) {
            try {
                Class<?> cls = Class.forName("org.apache.poi.xssf.usermodel.XSSFWorkbook");
                return (org.apache.poi.ss.usermodel.Workbook) cls.getDeclaredConstructor().newInstance();
            } catch (Throwable ex) { throw new Exception("XSSFWorkbook 생성 실패"); }
        }
    }

    public void closeWorkbook(org.apache.poi.ss.usermodel.Workbook wb) {
        if (wb == null) return;
        try { wb.getClass().getMethod("close").invoke(wb); } catch (Throwable ignore) {}
    }

    // =====================================================================
    // 2. 계층형 데이터 INSERT 및 UPSERT
    // =====================================================================

    @SuppressWarnings("unchecked")
    public void cascadeExcelInsert(
            Connection conn, org.apache.poi.ss.usermodel.Row row, List<?> structs, Map<?, ?> allMaps,
            String currentAlias, String parentId, Object iceObj, Object ukeyObj,
            Map<String, Set<String>> metaMap, List<?> rowSqls,
            Map<String, Object> psCache, Map<String, List<String>> sqlParamOrderCache,
            ExcelUploadEngineRepository.FastSequenceManager seqMgr,
            boolean keepEmptyValues
    ) throws Exception {

        // 현재 별칭에 해당하는 테이블 설정을 찾습니다.
        Map<String, Object> currentStruct = null;
        for (Object sObj : structs) {
            Map<String, Object> candidate = (Map<String, Object>) sObj;
            if (currentAlias.equals(candidate.get("alias"))) { currentStruct = candidate; break; }
        }
        if (currentStruct == null) return;

        String tableName = (String) currentStruct.get("table");
        if (!isValidSqlIdentifier(tableName)) throw new Exception("Invalid table name: " + tableName);

        Map<?, ?> aliasMap = (Map<?, ?>) allMaps.get(currentAlias);
        if (aliasMap == null) aliasMap = new java.util.LinkedHashMap<>();

        // UPSERT 키 컬럼 목록을 읽습니다.
        // 테이블 설정의 "upsert_keys"는 ["col1", "col2"] 형태의 목록입니다.
        List<String> upsertKeys = new ArrayList<>();
        Object upsertKeysObj = currentStruct.get("upsert_keys");
        if (upsertKeysObj instanceof List) {
            for (Object k : (List<?>) upsertKeysObj) {
                String ks = String.valueOf(k).trim();
                if (!ks.isEmpty() && isValidSqlIdentifier(ks)) upsertKeys.add(ks);
            }
        }
        boolean isUpsertMode = !upsertKeys.isEmpty();

        // 신규 레코드에 사용할 PK를 채번합니다.
        Map<String, Object> data = new HashMap<>();
        String newId = "", entityId = (String) currentStruct.get("ent_id");
        if (entityId == null || entityId.trim().isEmpty()) {
            String entCacheKey = "_ENT_ID_:" + tableName;
            entityId = (String) psCache.get(entCacheKey);
            if (entityId == null) {
                String fetched = repository.getEntityIdByTableName(conn, tableName);
                entityId = fetched != null ? fetched : "";
                psCache.put(entCacheKey, entityId);
            }
        }

        if (entityId != null && !entityId.trim().isEmpty()) {
            try {
                newId = seqMgr.getNextId(entityId);
            } catch (Exception se) {
                try {
                    java.lang.reflect.Method getEnt = (java.lang.reflect.Method) psCache.get("_ICE_ENT_METHOD_");
                    Object mapObj = psCache.get("_ICE_MAP_OBJ_");
                    if (getEnt != null && mapObj != null) {
                        Object entObj = getEnt.invoke(mapObj, entityId);
                        if (entObj != null) newId = (String) entObj.getClass().getMethod("fetchNewKey").invoke(entObj);
                    }
                } catch (Throwable iceEx) {
                    log.info("[ExcelUpload] ICE 채번 실패 (UniqueKey로 폴백): entityId={}, err={}", entityId, iceEx.getMessage());
                }
            }
        }
        if (newId == null || newId.trim().isEmpty()) {
            try {
                java.lang.reflect.Method ukeyFetch = (java.lang.reflect.Method) psCache.get("_UKEY_METHOD_");
                if (ukeyFetch != null) newId = (String) ukeyFetch.invoke(ukeyObj);
            } catch (Throwable ukEx) {
                log.error("[ExcelUpload] UniqueKey 채번 실패 - PK 생성 불가: {}", ukEx.getMessage());
                throw new Exception("PK 채번 오류: " + ukEx.getMessage());
                // 채번 오류는 호출부에서 해당 엑셀 행의 오류로 기록합니다.
            }
        }

        // 엑셀 셀과 시스템 값을 대상 컬럼에 매핑합니다.
        for (Map.Entry<?, ?> entry : aliasMap.entrySet()) {
            String dbCol    = (String) entry.getKey();
            String mappingVal = String.valueOf(entry.getValue());
            if (mappingVal == null || mappingVal.trim().isEmpty() || "null".equals(mappingVal)) continue;
            if (!isValidSqlIdentifier(dbCol)) throw new Exception("Invalid dest column: [" + dbCol + "]");

            if ("_AUTO_SEQ_".equals(mappingVal)) {
                data.put(dbCol, newId);
            } else if (isCurrentDateMapping(mappingVal)) {
                // 2026-06-20: 관리자 컬럼 매핑의 현재 날짜 특수값을 선택한 포맷으로 치환한다.
                data.put(dbCol, getCurrentDateValue(mappingVal));
            } else if ("_LOGIN_USER_".equals(mappingVal)) {
                // 2026-06-20: 관리자 컬럼 매핑의 현재 로그인 사용자 특수값을 업로드 요청값으로 치환한다.
                data.put(dbCol, getRuntimeMappingValue(psCache, "_LOGIN_USER_"));
            } else if ("_LOGIN_MTN_".equals(mappingVal)) {
                // 2026-06-20: 관리자 컬럼 매핑의 현재 로그인 MTN 특수값을 업로드 요청값으로 치환한다.
                data.put(dbCol, getRuntimeMappingValue(psCache, "_LOGIN_MTN_"));
            } else if (mappingVal.startsWith("_FIXED_:")) {
                data.put(dbCol, mappingVal.substring(8));
            } else if (mappingVal.startsWith("_REPLACE_:")) {
                String[] parts = mappingVal.split(":", 3);
                int excelIdx = Integer.parseInt(parts[1]);
                String rawVal = getCellValue(row.getCell(excelIdx)).trim();
                String rulesStr = parts.length > 2 ? parts[2] : "";
                for (String rule : rulesStr.split("\\|\\|")) {
                    String[] kv = rule.split("==", 2);
                    if (kv.length == 2 && rawVal.equals(kv[0].trim())) { rawVal = kv[1].trim(); break; }
                }
                data.put(dbCol, rawVal);
            } else if (mappingVal.startsWith("_UNIQUE_:")) {
                int excelIdx = Integer.parseInt(mappingVal.split(":", 2)[1]);
                String rawVal = getCellValue(row.getCell(excelIdx)).trim();
                if (!rawVal.isEmpty()) {
                    Map<String, Integer> uTrack = (Map<String, Integer>) psCache.get("_UNIQUE_TRACKER_");
                    if (uTrack == null) { uTrack = new HashMap<>(); psCache.put("_UNIQUE_TRACKER_", uTrack); }
                    String tKey = currentAlias + "." + dbCol + "::" + rawVal;
                    Integer cnt = uTrack.get(tKey);
                    if (cnt == null) { uTrack.put(tKey, 1); data.put(dbCol, rawVal); }
                    else { uTrack.put(tKey, cnt + 1); data.put(dbCol, rawVal + " (" + cnt + ")"); }
                } else { data.put(dbCol, ""); }
            } else {
                int excelIdx = Integer.parseInt(mappingVal);
                data.put(dbCol, getCellValue(row.getCell(excelIdx)));
            }
        }

        // 현재 레코드의 PK와 부모 레코드를 참조하는 FK를 설정합니다.
        String pkCol = (String) currentStruct.get("pk_col");
        if (pkCol != null && !pkCol.trim().isEmpty()) {
            if (!isValidSqlIdentifier(pkCol)) throw new Exception("Invalid PK column: [" + pkCol + "]");
            // UPSERT에서는 기존 행의 키를 유지하기 위해 신규 INSERT 분기에서만 채번값을 PK에 넣습니다.
            if (!isUpsertMode) {
                data.put(pkCol, newId);
            }
        }
        if (parentId != null) {
            String fkCol = (String) currentStruct.get("fk");
            if (fkCol != null && !fkCol.isEmpty()) {
                if (!isValidSqlIdentifier(fkCol)) throw new Exception("Invalid FK column: [" + fkCol + "]");
                data.put(fkCol, parentId);
            }
        }
        boolean recordExists = false;
        if (isUpsertMode) {
            recordExists = checkRecordExists(conn, tableName, upsertKeys, data, psCache);
        }
        String cascadeRecordId = newId;
        if (isUpsertMode && recordExists && pkCol != null && !pkCol.trim().isEmpty()) {
            // 2026-08-12 이준혁: 기존 행 UPDATE 시 자식 FK에 신규 채번값이 넘어가지 않도록 실제 PK를 사용한다.
            cascadeRecordId = resolveExistingRecordId(conn, tableName, pkCol, upsertKeys, data);
        }

        // DB에 배치를 보내기 전에 컬럼 제약을 확인하고 오류를 모읍니다.
        if (!data.isEmpty()) {
            Map<String, Object> colConstraints = (Map<String, Object>) psCache.get("_COL_CONSTRAINTS_:" + tableName);
            if (colConstraints == null) {
                colConstraints = repository.getColumnConstraints(conn, tableName);
                psCache.put("_COL_CONSTRAINTS_:" + tableName, colConstraints);
                log.info("[ExcelUpload][PreValid] \uC774\uC804 '{}' \uCEF4\uB7FC \uC81C\uC57D \uB85C\uB4DC \uC644\uB8CC - lengths={}, notnulls={}",
                        tableName,
                        ((Map<?,?>)colConstraints.get("lengths")).size(),
                        ((Set<?>)colConstraints.get("notnulls")).size());
            }
            @SuppressWarnings("unchecked")
            Map<String, Integer> colLengths  = (Map<String, Integer>) colConstraints.get("lengths");
            @SuppressWarnings("unchecked")
            Set<String>          colNotNulls = (Set<String>)          colConstraints.get("notnulls");

            List<String> colErrors = new ArrayList<>();
            for (Map.Entry<String, Object> entry : data.entrySet()) {
                String colLower = entry.getKey().toLowerCase();
                // String.length()는 바이트 수가 아닌 UTF-16 코드 단위 수를 반환합니다.
                // 최대 길이는 메타데이터의 getPrecision() 값을 사용합니다.
                String val = entry.getValue() == null ? "" : String.valueOf(entry.getValue()).trim();

                // 값의 문자열 길이가 컬럼의 최대 길이를 넘는지 확인합니다.
                if (colLengths != null) {
                    Integer maxLen = colLengths.get(colLower);
                    if (maxLen != null && maxLen > 0 && val.length() > maxLen) {
                        log.info("[ExcelUpload][PreValid] 길이 초과 감지: col={}, maxLen={}, inputLen={}", colLower, maxLen, val.length());
                        colErrors.add(entry.getKey() + ":길이초과(최대" + maxLen + "자,입력" + val.length() + "자)");
                    }
                }
                // NOT NULL 컬럼의 빈 값을 검사합니다. PK와 FK는 자동 설정 대상이므로 제외합니다.
                if (colNotNulls != null && colNotNulls.contains(colLower)) {
                    boolean isPkOrFk = colLower.equals(
                            currentStruct.get("pk_col") != null ? ((String)currentStruct.get("pk_col")).toLowerCase() : "__none__")
                            || (parentId != null && colLower.equals(
                            currentStruct.get("fk") != null ? ((String)currentStruct.get("fk")).toLowerCase() : "__none__"));
                    boolean preserveExistingValue = keepEmptyValues && isUpsertMode && recordExists && val.isEmpty();
                    if (!isPkOrFk && val.isEmpty() && !preserveExistingValue) {
                        log.info("[ExcelUpload][PreValid] NOT NULL 위반 감지: col={}", colLower);
                        colErrors.add(entry.getKey() + ":NOT_NULL");
                    }
                }
            }
            if (!colErrors.isEmpty()) {
                throw new Exception("[MULTI_COL] " + String.join("|", colErrors));
            }
        }


        // UPSERT 여부와 기존 행 존재 여부에 따라 INSERT 또는 UPDATE를 준비합니다.
        if (!data.isEmpty()) {

            if (isUpsertMode) {
                if (recordExists) {
                    // 기존 레코드 UPDATE
                    String updCacheKey = "UPD::" + tableName + "::" + currentAlias + "::" + (keepEmptyValues ? "KEEP_EMPTY" : "OVERWRITE");
                    PreparedStatement updPs = (PreparedStatement) psCache.get(updCacheKey);
                    List<String> updParamOrder = sqlParamOrderCache.get(updCacheKey);

                    if (updPs == null) {
                        Set<String> numericColumns = metaMap.get(tableName);
                        Object[] sqlInfo = makeUpdateSql(tableName, data, upsertKeys, numericColumns, keepEmptyValues);
                        String updateSql = (String) sqlInfo[0];
                        updPs = conn.prepareStatement(updateSql);
                        psCache.put(updCacheKey, updPs);
                        cacheSqlText(psCache, updCacheKey, updateSql);
                        updParamOrder = (List<String>) sqlInfo[1];
                        sqlParamOrderCache.put(updCacheKey, updParamOrder);
                        log.info("[ExcelUpload][UPDATE] Statement Cached - SQL: {}", updateSql);
                    }

                    Set<String> numericColumns = metaMap.get(tableName);
                    for (int pi = 0; pi < updParamOrder.size(); pi++) {
                        String col = updParamOrder.get(pi);
                        String val = data.get(col) == null ? "" : String.valueOf(data.get(col));
                        val = val.trim();
                        boolean numericColumn = numericColumns != null && numericColumns.contains(col.toLowerCase());
                        if (!keepEmptyValues && val.isEmpty() && numericColumn) val = "0";
                        if (keepEmptyValues && !upsertKeys.contains(col) && val.isEmpty()) {
                            // Bind an SQL NULL for an empty SET value so COALESCE keeps the existing column value.
                            // This avoids comparing differently collated strings in NULLIF(?, '').
                            updPs.setNull(pi + 1, numericColumn ? Types.NUMERIC : Types.VARCHAR);
                        } else {
                            updPs.setString(pi + 1, val);
                        }
                    }
                    List<String> updLogParams = new ArrayList<>();
                    for (String col : updParamOrder) {
                        updLogParams.add(data.get(col) == null ? null : String.valueOf(data.get(col)).trim());
                    }
                    logPreparedSql(getCachedSqlText(psCache, updCacheKey), updLogParams);
                    Map<String, Object> updateAudit = buildUpdateAudit(conn, tableName, upsertKeys,
                            data, numericColumns, keepEmptyValues, row, psCache, cascadeRecordId, ukeyObj);
                    updPs.addBatch();

                    // 배치 트래커에 UPDATE 대상 엑셀 행을 등록합니다.
                    Map<String, List<org.apache.poi.ss.usermodel.Row>> batchTracker =
                        (Map<String, List<org.apache.poi.ss.usermodel.Row>>) psCache.get("_BATCH_TRACKER_");
                    if (batchTracker == null) {
                        batchTracker = new java.util.LinkedHashMap<>();
                        psCache.put("_BATCH_TRACKER_", batchTracker);
                    }
                    List<org.apache.poi.ss.usermodel.Row> rowQueue = batchTracker.get(updCacheKey);
                    if (rowQueue == null) { rowQueue = new ArrayList<>(); batchTracker.put(updCacheKey, rowQueue); }
                    rowQueue.add(row);

                    Map<String, List<Map<String, Object>>> auditTracker =
                            (Map<String, List<Map<String, Object>>>) psCache.get("_UPDATE_AUDIT_TRACKER_");
                    if (auditTracker == null) {
                        auditTracker = new LinkedHashMap<>();
                        psCache.put("_UPDATE_AUDIT_TRACKER_", auditTracker);
                    }
                    List<Map<String, Object>> auditQueue = auditTracker.get(updCacheKey);
                    if (auditQueue == null) {
                        auditQueue = new ArrayList<>();
                        auditTracker.put(updCacheKey, auditQueue);
                    }
                    // 2026-08-12 이준혁: 배치 결과 순서와 맞추기 위해 변경이 없는 UPDATE도 null로 자리를 유지한다.
                    auditQueue.add(updateAudit);

                    log.info("[ExcelUpload][UPDATE] 레코드 업데이트 배치 등록 완료 (키: {})", upsertKeys);

                } else {
                    // 신규 레코드 INSERT
                    // 신규 INSERT에 사용할 PK에 채번값을 넣습니다.
                    if (pkCol != null && !pkCol.trim().isEmpty()) {
                        data.put(pkCol, newId);
                    }
                    addInsertBatch(conn, tableName, currentAlias, pkCol, newId, data, metaMap, psCache, sqlParamOrderCache, row);
                    log.info("[ExcelUpload][INSERT] \uCD08\uae30 \uC778\uc2a4\ud134\uc2a4 \ubc30\uce58 \ub4f1\ub85d (upsert \ubaa8\ub4dc)");
                }

            } else {
                // UPSERT 키가 없는 경우 INSERT 배치에 추가합니다.
                addInsertBatch(conn, tableName, currentAlias, pkCol, newId, data, metaMap, psCache, sqlParamOrderCache, row);
            }

            // 일반 INSERT에서 임시 키 테이블에 대상 레코드의 PK를 기록합니다.
            if (!isUpsertMode && pkCol != null && !pkCol.trim().isEmpty() && newId != null && !newId.trim().isEmpty()) {
                repository.insertTempUploadKey(conn, currentAlias, tableName, pkCol, newId, psCache);
            }

            // Row-SQL 토큰을 치환하고 실행할 SQL을 배치에 추가합니다.
            if (rowSqls != null && !rowSqls.isEmpty()) {
                Map<String, String> tokens = new HashMap<>();
                tokens.put("ALIAS",     currentAlias);
                tokens.put("TABLE",     tableName);
                tokens.put("PK_COL",    pkCol == null ? "" : pkCol);
                tokens.put("NEW_ID",    cascadeRecordId == null ? "" : cascadeRecordId);
                tokens.put("PARENT_ID", parentId == null ? "" : parentId);
                if (row != null) {
                    for (int ci = 0; ci < row.getLastCellNum(); ci++) {
                        tokens.put("COL_" + ci, getCellValue(row.getCell(ci)));
                    }
                }
                for (Map.Entry<String, Object> de : data.entrySet()) {
                    tokens.put(de.getKey(), de.getValue() == null ? "" : String.valueOf(de.getValue()));
                }
                // A reserved Row-SQL token sourced only from the authenticated user's session context.
                // Add it last so a mapped DB column named mtn_id cannot override the login MTN value.
                tokens.put("mtn_id", getRuntimeMappingValue(psCache, "_LOGIN_MTN_"));
                try {
                    Statement rowStmt = (Statement) psCache.get("_ROW_SQL_STMT_");
                    if (rowStmt == null) { rowStmt = conn.createStatement(); psCache.put("_ROW_SQL_STMT_", rowStmt); }
                    for (Object obj : rowSqls) {
                        Map<?, ?> sqlObj = (Map<?, ?>) obj;
                        String sql = (String) sqlObj.get("sql");
                        if (sql != null && !sql.trim().isEmpty()) {
                            String trimmedSql = replaceTokens(sql.trim(), tokens).trim();
                            if (!trimmedSql.startsWith("--")) {
                                logPlainSql(trimmedSql);
                                rowStmt.addBatch(trimmedSql);
                            }
                        }
                    }
                } catch (Throwable rowSqlEx) {
                    throw new Exception("Row-SQL 쿼리 배치 추가 오류 (NEW_ID=" + newId + "): " + rowSqlEx.getMessage());
                }
            }
        }

        // 현재 테이블의 PK를 부모 키로 전달해 하위 테이블을 재귀 처리합니다.
        for (Object sObj : structs) {
            Map<String, Object> s = (Map<String, Object>) sObj;
            if (currentAlias.equals(s.get("parent"))) {
                cascadeExcelInsert(conn, row, structs, allMaps, (String) s.get("alias"),
                        cascadeRecordId, iceObj, ukeyObj, metaMap, rowSqls, psCache, sqlParamOrderCache, seqMgr, keepEmptyValues);
            }
        }
    }

    private String resolveExistingRecordId(Connection conn, String tableName, String pkCol,
            List<String> upsertKeys, Map<String, Object> data) throws Exception {
        Object mappedPk = data.get(pkCol);
        if (mappedPk != null && !String.valueOf(mappedPk).trim().isEmpty()) {
            return String.valueOf(mappedPk).trim();
        }

        StringBuilder sql = new StringBuilder("SELECT ").append(pkCol)
                .append(" FROM ").append(tableName).append(" WHERE ");
        for (int i = 0; i < upsertKeys.size(); i++) {
            if (i > 0) sql.append(" AND ");
            sql.append(upsertKeys.get(i)).append(" = ?");
        }
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < upsertKeys.size(); i++) {
                Object value = data.get(upsertKeys.get(i));
                ps.setString(i + 1, value == null ? "" : String.valueOf(value).trim());
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String existingId = rs.getString(1);
                    if (existingId != null && !existingId.trim().isEmpty()) return existingId.trim();
                }
            }
        }
        throw new Exception("기존 행의 PK를 확인할 수 없습니다: " + tableName + "." + pkCol);
    }

    /**
     * 데이터를 공통 INSERT 배치에 추가합니다.
     */
    @SuppressWarnings("unchecked")
    private void addInsertBatch(
            Connection conn, String tableName, String currentAlias,
            String pkCol, String newId, Map<String, Object> data,
            Map<String, Set<String>> metaMap,
            Map<String, Object> psCache,
            Map<String, List<String>> sqlParamOrderCache,
            org.apache.poi.ss.usermodel.Row row
    ) throws Exception {
        String cacheKey = tableName + "::" + currentAlias;
        PreparedStatement ps = (PreparedStatement) psCache.get(cacheKey);
        List<String> paramOrder = sqlParamOrderCache.get(cacheKey);

        if (ps == null) {
            Set<String> numericColumns = metaMap.get(tableName);
            Object[] sqlInfo = makeInsertSql(tableName, data, numericColumns);
            String insertSql = (String) sqlInfo[0];
            ps = conn.prepareStatement(insertSql);
            psCache.put(cacheKey, ps);
            cacheSqlText(psCache, cacheKey, insertSql);
            paramOrder = new ArrayList<>(data.keySet());
            sqlParamOrderCache.put(cacheKey, paramOrder);
            log.info("[ExcelUpload][INSERT] Statement Cached - SQL: {}", insertSql);
        }

        Set<String> numericColumns = metaMap.get(tableName);
        for (int pi = 0; pi < paramOrder.size(); pi++) {
            String col = paramOrder.get(pi);
            String val = data.get(col) == null ? "" : String.valueOf(data.get(col));
            val = val.trim();
            if (val.isEmpty() && numericColumns != null && numericColumns.contains(col.toLowerCase())) val = "0";
            ps.setString(pi + 1, val);
        }
        List<String> insertLogParams = new ArrayList<>();
        for (String col : paramOrder) {
            insertLogParams.add(data.get(col) == null ? null : String.valueOf(data.get(col)).trim());
        }
        logPreparedSql(getCachedSqlText(psCache, cacheKey), insertLogParams);
        ps.addBatch();

        // 배치 오류를 엑셀 행과 연결할 수 있도록 원본 행을 기록합니다.
        Map<String, List<org.apache.poi.ss.usermodel.Row>> batchTracker =
            (Map<String, List<org.apache.poi.ss.usermodel.Row>>) psCache.get("_BATCH_TRACKER_");
        if (batchTracker == null) {
            batchTracker = new java.util.LinkedHashMap<>();
            psCache.put("_BATCH_TRACKER_", batchTracker);
        }
        List<org.apache.poi.ss.usermodel.Row> rowQueue = batchTracker.get(cacheKey);
        if (rowQueue == null) { rowQueue = new ArrayList<>(); batchTracker.put(cacheKey, rowQueue); }
        rowQueue.add(row);
    }

    /**
     * UPSERT 키와 일치하는 레코드가 DB에 있는지 확인합니다.
     * 존재 확인용 PreparedStatement는 "_CHK_" 접두사로 캐싱합니다.
     * flushBatch에서 해당 문장을 배치 실행 대상에서 제외합니다.
     */
    private Map<String, Object> buildUpdateAudit(
            Connection conn, String tableName, List<String> upsertKeys,
            Map<String, Object> data, Set<String> numericColumns, boolean keepEmptyValues,
            org.apache.poi.ss.usermodel.Row row, Map<String, Object> psCache,
            String recordId, Object ukeyObj
    ) throws Exception {
        List<String> selectedColumns = new ArrayList<>(data.keySet());
        if (selectedColumns.isEmpty()) return null;

        StringBuilder sql = new StringBuilder("SELECT ");
        sql.append(String.join(", ", selectedColumns)).append(" FROM ").append(tableName).append(" WHERE ");
        for (int i = 0; i < upsertKeys.size(); i++) {
            if (i > 0) sql.append(" AND ");
            sql.append(upsertKeys.get(i)).append(" = ?");
        }

        Map<String, Object> existing = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < upsertKeys.size(); i++) {
                Object keyValue = data.get(upsertKeys.get(i));
                ps.setString(i + 1, keyValue == null ? "" : String.valueOf(keyValue).trim());
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                for (String col : selectedColumns) existing.put(col, rs.getObject(col));
            }
        }

        Map<String, Object> keys = new LinkedHashMap<>();
        Map<String, Object> before = new LinkedHashMap<>();
        Map<String, Object> after = new LinkedHashMap<>();
        List<String> changedColumns = new ArrayList<>();
        for (String key : upsertKeys) keys.put(key, existing.get(key));

        for (String col : selectedColumns) {
            if (upsertKeys.contains(col)) continue;
            Object oldObject = existing.get(col);
            String oldValue = oldObject == null ? "" : String.valueOf(oldObject);
            String requested = data.get(col) == null ? "" : String.valueOf(data.get(col)).trim();
            String effective = requested;
            if (keepEmptyValues && requested.isEmpty()) effective = oldValue;
            if (!keepEmptyValues && requested.isEmpty()
                    && numericColumns != null && numericColumns.contains(col.toLowerCase(Locale.ROOT))) {
                effective = "0";
            }
            if (!Objects.equals(oldValue, effective)) {
                changedColumns.add(col);
                before.put(col, oldObject);
                after.put(col, effective);
            }
        }
        if (changedColumns.isEmpty()) return null;

        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("hist_id", contextValue(psCache, "_AUDIT_HIST_ID_"));
        audit.put("upload_id", contextValue(psCache, "_AUDIT_UPLOAD_ID_"));
        audit.put("job_id", contextValue(psCache, "_AUDIT_JOB_ID_"));
        audit.put("table_name", tableName);
        audit.put("key_json", toAuditJson(keys));
        audit.put("before_json", toAuditJson(before));
        audit.put("after_json", toAuditJson(after));
        audit.put("changed_columns_json", toAuditJson(changedColumns));
        audit.put("excel_row_no", row == null ? 0 : row.getRowNum() + 1);
        audit.put("updated_emp_id", contextValue(psCache, "_AUDIT_UPDATED_EMP_ID_"));
        attachEntityHistory(conn, tableName, upsertKeys, data, existing, before, after,
                changedColumns, recordId, ukeyObj, psCache, audit);
        return audit;
    }

    @SuppressWarnings("unchecked")
    private void attachEntityHistory(
            Connection conn, String tableName, List<String> upsertKeys, Map<String, Object> data,
            Map<String, Object> existing, Map<String, Object> before, Map<String, Object> after,
            List<String> changedColumns, String recordId, Object ukeyObj,
            Map<String, Object> psCache, Map<String, Object> audit
    ) throws Exception {
        String historyTable = historyTableName(tableName);
        String historyColumnCacheKey = "_ENTITY_HISTORY_COLUMNS_:" + historyTable.toLowerCase(Locale.ROOT);
        Set<String> historyColumns = (Set<String>) psCache.get(historyColumnCacheKey);
        if (historyColumns == null) {
            historyColumns = repository.getTableColumnNamesIfExists(conn, historyTable);
            psCache.put(historyColumnCacheKey, historyColumns);
        }
        // 2026-08-14 이준혁: 엔터티 HISTORY 테이블이 없는 환경은 기존 업로드 방식 그대로 처리한다.
        if (historyColumns.isEmpty()) return;

        Set<String> required = new LinkedHashSet<>(Arrays.asList(
                "his_id", "his_src_id", "his_usr_id", "his_reg_dttm", "his_info",
                "his_tas_id", "his_dpt_id", "his_emp_id", "his_current", "his_fld_id",
                "his_fld_name", "his_fld_oval", "his_fld_nval"));
        if (!historyColumns.containsAll(required)) {
            Set<String> missing = new LinkedHashSet<>(required);
            missing.removeAll(historyColumns);
            throw new Exception(historyTable + " HISTORY 필수 컬럼이 없습니다: " + missing);
        }

        java.lang.reflect.Method fetchNewKey = (java.lang.reflect.Method) psCache.get("_UKEY_METHOD_");
        if (fetchNewKey == null || ukeyObj == null) {
            throw new Exception(historyTable + " 이력 HIS_ID 채번을 위한 UniqueKey를 사용할 수 없습니다.");
        }
        String historyId;
        try {
            historyId = String.valueOf(fetchNewKey.invoke(ukeyObj));
        } catch (Throwable e) {
            throw new Exception(historyTable + " 이력 HIS_ID 채번 실패: " + e.getMessage(), e);
        }
        if (historyId.trim().isEmpty() || "null".equalsIgnoreCase(historyId)) {
            throw new Exception(historyTable + " 이력 HIS_ID가 생성되지 않았습니다.");
        }

        String fieldCacheKey = "_ENTITY_HISTORY_FIELDS_:" + tableName.toLowerCase(Locale.ROOT);
        Map<String, Map<String, String>> fieldMetadata =
                (Map<String, Map<String, String>>) psCache.get(fieldCacheKey);
        if (fieldMetadata == null) {
            fieldMetadata = repository.getEntityFieldMetadata(conn, tableName);
            psCache.put(fieldCacheKey, fieldMetadata);
        }

        String sourceId = recordId == null ? "" : recordId.trim();
        if (sourceId.isEmpty() && !upsertKeys.isEmpty()) {
            Object key = existing.get(upsertKeys.get(0));
            sourceId = key == null ? "" : String.valueOf(key).trim();
        }
        List<Map<String, Object>> fieldRows = new ArrayList<>();
        String tablePart = tableName;
        int dot = tablePart.lastIndexOf('.');
        if (dot >= 0) tablePart = tablePart.substring(dot + 1);
        for (String column : changedColumns) {
            Map<String, String> meta = fieldMetadata.get(column.toLowerCase(Locale.ROOT));
            String fieldId = meta == null ? "" : nullToEmpty(meta.get("field_id"));
            if (fieldId.isEmpty()) fieldId = tablePart.toUpperCase(Locale.ROOT) + "/" + column.toUpperCase(Locale.ROOT);
            String fieldName = meta == null ? "" : nullToEmpty(meta.get("field_name"));
            if (fieldName.isEmpty()) fieldName = column;

            Map<String, Object> fieldRow = new LinkedHashMap<>();
            fieldRow.put("field_id", fieldId);
            fieldRow.put("field_name", fieldName);
            fieldRow.put("old_value", before.get(column) == null ? "" : String.valueOf(before.get(column)));
            fieldRow.put("new_value", after.get(column) == null ? "" : String.valueOf(after.get(column)));
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("id", fieldId);
            info.put("name", fieldName);
            info.put("oval", fieldRow.get("old_value"));
            info.put("nval", fieldRow.get("new_value"));
            fieldRow.put("info_json", toAuditJson(Collections.singletonList(info)));
            fieldRows.add(fieldRow);
        }

        audit.put("entity_history_table", historyTable);
        audit.put("entity_history_columns", historyColumns);
        audit.put("entity_history_id", historyId);
        audit.put("entity_history_src_id", sourceId);
        audit.put("entity_history_usr_id", contextValue(psCache, "_AUDIT_UPDATED_EMP_ID_"));
        audit.put("entity_history_reg_dttm", new java.text.SimpleDateFormat("yyyyMMddHHmmss").format(new java.util.Date()));
        audit.put("entity_history_tas_id", repository.findExistingTaskId(conn, tableName, upsertKeys, data));
        audit.put("entity_history_dpt_id", contextValue(psCache, "_AUDIT_DPT_ID_"));
        audit.put("entity_history_emp_id", contextValue(psCache, "_AUDIT_UPDATED_EMP_ID_"));
        audit.put("entity_history_mtn_id", contextValue(psCache, "_AUDIT_MTN_ID_"));
        audit.put("entity_history_rows", fieldRows);
    }

    private String historyTableName(String tableName) {
        int dot = tableName.lastIndexOf('.');
        return dot < 0 ? tableName + "_history"
                : tableName.substring(0, dot + 1) + tableName.substring(dot + 1) + "_history";
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private String contextValue(Map<String, Object> context, String key) {
        Object value = context == null ? null : context.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    private String toAuditJson(Object value) {
        if (value == null) return "null";
        if (value instanceof Number || value instanceof Boolean) return String.valueOf(value);
        if (value instanceof Map) {
            StringBuilder out = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                if (!first) out.append(',');
                out.append(toAuditJson(String.valueOf(entry.getKey()))).append(':').append(toAuditJson(entry.getValue()));
                first = false;
            }
            return out.append('}').toString();
        }
        if (value instanceof Iterable) {
            StringBuilder out = new StringBuilder("[");
            boolean first = true;
            for (Object item : (Iterable<?>) value) {
                if (!first) out.append(',');
                out.append(toAuditJson(item));
                first = false;
            }
            return out.append(']').toString();
        }
        String text = String.valueOf(value);
        StringBuilder escaped = new StringBuilder(text.length() + 2).append('"');
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            switch (ch) {
                case '"': escaped.append("\\\""); break;
                case '\\': escaped.append("\\\\"); break;
                case '\b': escaped.append("\\b"); break;
                case '\f': escaped.append("\\f"); break;
                case '\n': escaped.append("\\n"); break;
                case '\r': escaped.append("\\r"); break;
                case '\t': escaped.append("\\t"); break;
                default:
                    if (ch < 0x20) escaped.append(String.format("\\u%04x", (int) ch));
                    else escaped.append(ch);
            }
        }
        return escaped.append('"').toString();
    }

    @SuppressWarnings("unchecked")
    private boolean checkRecordExists(
            Connection conn, String tableName,
            List<String> keyCols, Map<String, Object> data,
            Map<String, Object> psCache
    ) {
        // UPSERT 키가 하나라도 비어 있으면 기존 행을 조회할 수 없어 신규 INSERT로 처리합니다.
        for (String keyCol : keyCols) {
            Object val = data.get(keyCol);
            if (val == null || String.valueOf(val).trim().isEmpty()) {
                log.info("[ExcelUpload][UPSERT] \uB370\uC774\uD130\uC14B \uAD6C\uC131 \uCEF4\uB7FC '{}' \uAC12\uC774 \uBE44\uC5B4\uC11C INSERT\uB85C \uCC98\uB9AC\uD569\uB2C8\uB2E4.", keyCol);
                return false;
            }
        }

        // 존재 확인용 문장에 배치 실행 제외용 접두사를 붙입니다.
        String chkKey = "_CHK_" + tableName + "_" + String.join("_", keyCols);
        try {
            PreparedStatement chkPs = (PreparedStatement) psCache.get(chkKey);
            String chkSql = getCachedSqlText(psCache, chkKey);
            if (chkPs == null) {
                StringBuilder whereSb = new StringBuilder();
                for (int i = 0; i < keyCols.size(); i++) {
                    if (i > 0) whereSb.append(" AND ");
                    whereSb.append(keyCols.get(i)).append(" = ?");
                }
                chkSql = "SELECT COUNT(*) FROM " + tableName + " WHERE " + whereSb;
                chkPs = conn.prepareStatement(chkSql);
                psCache.put(chkKey, chkPs);
                cacheSqlText(psCache, chkKey, chkSql);
                log.info("[ExcelUpload][UPSERT] \uC874\uC7AC \uD655\uC778 SQL \uCE90\uC2F1: {}", chkSql);
            }

            for (int i = 0; i < keyCols.size(); i++) {
                String val = String.valueOf(data.get(keyCols.get(i))).trim();
                chkPs.setString(i + 1, val);
            }
            List<String> chkLogParams = new ArrayList<>();
            for (String keyCol : keyCols) {
                chkLogParams.add(data.get(keyCol) == null ? null : String.valueOf(data.get(keyCol)).trim());
            }
            logPreparedSql(chkSql, chkLogParams);

            try (ResultSet rs = chkPs.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        } catch (Exception e) {
            log.info("[ExcelUpload][UPSERT] \uC874\uC7AC \uD655\uC778 \uC2E4\uD328 (INSERT\uB85C \uCC98\uB9AC): {}", e.getMessage());
            return false;
        }
    }

    // =====================================================================
    // 2-1. 업로드 사전 검증
    // =====================================================================
    @SuppressWarnings("unchecked")
    public void validateCascadeRow(
            Connection conn,
            org.apache.poi.ss.usermodel.Row row,
            List<?> structs,
            Map<?, ?> allMaps,
            String currentAlias,
            String parentId,
            Map<String, Object> validateCache
    ) throws Exception {
        Map<String, Object> currentStruct = null;
        for (Object sObj : structs) {
            Map<String, Object> candidate = (Map<String, Object>) sObj;
            if (currentAlias.equals(candidate.get("alias"))) {
                currentStruct = candidate;
                break;
            }
        }
        if (currentStruct == null) return;

        String tableName = (String) currentStruct.get("table");
        if (!isValidSqlIdentifier(tableName)) throw new Exception("Invalid table name: " + tableName);

        Map<?, ?> aliasMap = (Map<?, ?>) allMaps.get(currentAlias);
        if (aliasMap == null) aliasMap = new LinkedHashMap<>();

        Map<String, Object> data = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : aliasMap.entrySet()) {
            String dbCol = String.valueOf(entry.getKey());
            if (!isValidSqlIdentifier(dbCol)) throw new Exception("Invalid dest column: [" + dbCol + "]");

            String mappingVal = String.valueOf(entry.getValue());
            if (mappingVal == null || mappingVal.trim().isEmpty() || "null".equals(mappingVal)) continue;

            data.put(dbCol, resolveMappingValueForValidation(row, mappingVal.trim()));
        }

        String pkCol = (String) currentStruct.get("pk_col");
        if (pkCol != null && !pkCol.trim().isEmpty()) data.put(pkCol, "__AUTO__");
        if (parentId != null) {
            String fkCol = (String) currentStruct.get("fk");
            if (fkCol != null && !fkCol.trim().isEmpty()) data.put(fkCol, parentId);
        }

        Map<String, Object> colConstraints = (Map<String, Object>) validateCache.get("_VAL_COL_CONSTRAINTS_:" + tableName);
        if (colConstraints == null) {
            colConstraints = repository.getColumnConstraints(conn, tableName);
            validateCache.put("_VAL_COL_CONSTRAINTS_:" + tableName, colConstraints);
        }
        Map<String, Integer> colLengths = (Map<String, Integer>) colConstraints.get("lengths");
        Set<String> colNotNulls = (Set<String>) colConstraints.get("notnulls");

        List<String> colErrors = new ArrayList<>();
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            String colLower = entry.getKey().toLowerCase();
            String val = entry.getValue() == null ? "" : String.valueOf(entry.getValue()).trim();

            if (colLengths != null) {
                Integer maxLen = colLengths.get(colLower);
                if (maxLen != null && maxLen > 0 && val.length() > maxLen) {
                    colErrors.add(entry.getKey() + ":길이초과(최대" + maxLen + "자,입력" + val.length() + "자)");
                }
            }
            if (colNotNulls != null && colNotNulls.contains(colLower)) {
                boolean isPkOrFk = colLower.equals(pkCol != null ? pkCol.toLowerCase() : "__none__")
                        || (parentId != null && colLower.equals(
                                currentStruct.get("fk") != null ? String.valueOf(currentStruct.get("fk")).toLowerCase() : "__none__"));
                if (!isPkOrFk && val.isEmpty()) {
                    colErrors.add(entry.getKey() + ":NOT_NULL");
                }
            }
        }
        if (!colErrors.isEmpty()) throw new Exception("[MULTI_COL] " + String.join("|", colErrors));

        for (Object sObj : structs) {
            Map<String, Object> child = (Map<String, Object>) sObj;
            String parentAlias = String.valueOf(child.get("parent"));
            String childAlias = String.valueOf(child.get("alias"));
            if (currentAlias.equals(parentAlias)
                    && childAlias != null && !childAlias.trim().isEmpty()
                    && !currentAlias.equals(childAlias)) {
                validateCascadeRow(conn, row, structs, allMaps, childAlias, "__PARENT__", validateCache);
            }
        }
    }

    private String resolveMappingValueForValidation(org.apache.poi.ss.usermodel.Row row, String mappingVal) throws Exception {
        if ("_AUTO_SEQ_".equals(mappingVal)) return "__AUTO__";
        // 2026-06-20: 시스템 매핑값은 엑셀 인덱스가 아니므로 검증 단계에서 대표값으로 치환한다.
        if (isCurrentDateMapping(mappingVal)) return getCurrentDateValue(mappingVal);
        if ("_LOGIN_USER_".equals(mappingVal) || "_LOGIN_MTN_".equals(mappingVal)) return "__SYSTEM__";
        if (mappingVal.startsWith("_FIXED_:")) return mappingVal.substring(8);

        if (mappingVal.startsWith("_REPLACE_:")) {
            String[] parts = mappingVal.split(":", 3);
            if (parts.length < 3) return "";
            int excelIdx = parseExcelIndex(parts[1]);
            String rawVal = getCellValue(row.getCell(excelIdx)).trim();
            String rulesStr = parts[2];
            for (String rule : rulesStr.split("\\|\\|")) {
                String[] kv = rule.split("==", 2);
                if (kv.length == 2 && rawVal.equals(kv[0].trim())) {
                    rawVal = kv[1].trim();
                    break;
                }
            }
            return rawVal;
        }

        if (mappingVal.startsWith("_UNIQUE_:")) {
            int excelIdx = parseExcelIndex(mappingVal.split(":", 2)[1]);
            return getCellValue(row.getCell(excelIdx)).trim();
        }

        int excelIdx = parseExcelIndex(mappingVal);
        return getCellValue(row.getCell(excelIdx)).trim();
    }

    // 2026-06-20: 관리자 컬럼 매핑의 현재 날짜 특수값 여부를 판별한다.
    private boolean isCurrentDateMapping(String mappingVal) {
        return "_CURRENT_DTM_COMPACT_".equals(mappingVal)
                || "_CURRENT_DATE_COMPACT_".equals(mappingVal)
                || "_CURRENT_DATE_".equals(mappingVal)
                || "_CURRENT_DATETIME_MIN_".equals(mappingVal)
                || "_CURRENT_DATETIME_SEC_".equals(mappingVal);
    }

    // 2026-06-20: 관리자 컬럼 매핑의 현재 날짜 특수값을 선택한 날짜 포맷으로 제공한다.
    private String getCurrentDateValue(String mappingVal) {
        String pattern = "yyyy-MM-dd";
        if ("_CURRENT_DTM_COMPACT_".equals(mappingVal)) {
            pattern = "yyyyMMddHHmmss";
        } else if ("_CURRENT_DATE_COMPACT_".equals(mappingVal)) {
            pattern = "yyyyMMdd";
        } else if ("_CURRENT_DATETIME_MIN_".equals(mappingVal)) {
            pattern = "yyyy-MM-dd HH:mm";
        } else if ("_CURRENT_DATETIME_SEC_".equals(mappingVal)) {
            pattern = "yyyy-MM-dd HH:mm:ss";
        }
        return new java.text.SimpleDateFormat(pattern).format(new java.util.Date());
    }

    // 2026-06-20: 업로드 요청 시 캐시에 담아둔 로그인 사용자/MTN 값을 컬럼 매핑에 사용한다.
    private String getRuntimeMappingValue(Map<String, Object> psCache, String key) {
        if (psCache == null || key == null) {
            return "";
        }
        Object value = psCache.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    private int parseExcelIndex(String raw) throws Exception {
        try {
            return Integer.parseInt(raw.trim());
        } catch (Throwable e) {
            throw new Exception("Invalid excel column index: " + raw);
        }
    }

    // =====================================================================
    // 3. 배치 실행 및 캐시 정리
    // =====================================================================

    @SuppressWarnings("unchecked")
    public void flushBatch(
            Connection conn,
            Map<String, Object> psCache,
            List<org.apache.poi.ss.usermodel.Row> errorRows,
            List<String> errorMsgs,
            int[] counters  // [0] 성공 건수, [1] 실패 건수 누적
    ) throws Exception {
        Map<String, List<org.apache.poi.ss.usermodel.Row>> batchTracker =
            (Map<String, List<org.apache.poi.ss.usermodel.Row>>) psCache.get("_BATCH_TRACKER_");
        Map<String, List<Map<String, Object>>> auditTracker =
            (Map<String, List<Map<String, Object>>>) psCache.get("_UPDATE_AUDIT_TRACKER_");

        for (Map.Entry<String, Object> entry : psCache.entrySet()) {
            String key = entry.getKey();

            // "_CHK_" 접두사는 존재 확인용 문장이므로 배치 실행에서 제외합니다.
            if (key.startsWith("_CHK_")) continue;

            // 임시 키 배치만 이 루프에서 실행하고, 나머지 내부 항목과 Row-SQL은 건너뜁니다.
            if (key.startsWith("_") && !"_TMP_KEY_PS_".equals(key)) continue;

            Object obj = entry.getValue();
            List<org.apache.poi.ss.usermodel.Row> trackedRows = (batchTracker != null) ? batchTracker.get(key) : null;
            List<Map<String, Object>> trackedAudits = (auditTracker != null) ? auditTracker.get(key) : null;

            if (obj instanceof PreparedStatement) {
                PreparedStatement ps = (PreparedStatement) obj;

                if ("_TMP_KEY_PS_".equals(key)) {
                    try {
                        ps.executeBatch();
                    } catch (Throwable ignore) {
                        log.info("[ExcelUpload] _TMP_KEY_PS_ 배치 실행 중 무시된 오류: {}", ignore.getMessage());
                    }
                    continue;
                }

                // UPD:: 접두사로 UPDATE 배치 여부를 구분합니다.
                boolean isUpdateBatch = key.startsWith("UPD::");

                try {
                    int[] updateCounts = ps.executeBatch();
                    counters[0] += (trackedRows != null) ? trackedRows.size() : updateCounts.length;
                    if (isUpdateBatch) persistSuccessfulUpdateAudits(conn, trackedAudits, updateCounts);
                    if (isUpdateBatch) log.info("[ExcelUpload] UPDATE 배치 {}건 완료", updateCounts.length);

                } catch (java.sql.BatchUpdateException bue) {
                    int[] updateCounts = bue.getUpdateCounts();
                    String batchType = isUpdateBatch ? "UPDATE" : "INSERT";
                    log.error("[ExcelUpload] BatchUpdateException [{}][{}] - updateCounts 길이={}, 전체 행 수={}",
                            batchType, key, updateCounts.length, trackedRows != null ? trackedRows.size() : "unknown");

                    if (trackedRows != null) {
                        for (int idx = 0; idx < trackedRows.size(); idx++) {
                            if (idx < updateCounts.length) {
                                if (updateCounts[idx] == Statement.EXECUTE_FAILED) {
                                    // 드라이버가 실패를 명시한 행입니다.
                                    counters[1]++;
                                    errorRows.add(trackedRows.get(idx));
                                    errorMsgs.add(batchType + " 배치 실패: " + bue.getMessage());
                                    log.error("[ExcelUpload] 배치 내 {}번째 행 실패 (EXECUTE_FAILED): {}", idx + 1, bue.getMessage());
                                } else {
                                    // 실패로 표시되지 않은 결과는 성공으로 집계합니다. 영향 행이 0건이거나 건수를 알 수 없는 결과도 포함합니다.
                                    counters[0]++;
                                }
                            } else {
                                // 결과 배열에 없는 항목은 배치가 중단되어 실행되지 않은 행입니다.
                                counters[1]++;
                                errorRows.add(trackedRows.get(idx));
                                errorMsgs.add(batchType + " 배치 선행 오류로 취소 (미실행): " + bue.getMessage());
                                log.info("[ExcelUpload] 배치 내 {}번째 행은 선행 오류로 취소 처리", idx + 1);
                            }
                        }
                    } else {
                        // 원본 행을 특정할 수 없으면 실패 건수와 메시지만 기록합니다.
                        counters[1]++;
                        errorRows.add(null); // 호출부에서 원본 행을 알 수 없는 오류를 구분하도록 null을 저장합니다.
                        errorMsgs.add("배치 실패 (행 특정 불가): " + bue.getMessage());
                        log.error("[ExcelUpload] 배치 오류 (Row 추적 없음): {}", bue.getMessage());
                    }
                    if (isUpdateBatch) persistSuccessfulUpdateAudits(conn, trackedAudits, updateCounts);

                } catch (UpdateAuditPersistenceException e) {
                    throw e;
                } catch (Throwable e) {
                    String errMsg = (e.getMessage() != null) ? e.getMessage() : e.toString();
                    log.error("[ExcelUpload] executeBatch() 미분류 오류 [{}]: {}", key, errMsg);
                    if (trackedRows != null) {
                        for (org.apache.poi.ss.usermodel.Row r : trackedRows) {
                            counters[1]++;
                            errorRows.add(r);
                            errorMsgs.add("배치 실행 오류: " + errMsg);
                        }
                    } else {
                        // 원본 행을 특정할 수 없으면 실패 건수와 메시지만 기록합니다.
                        counters[1]++;
                        errorRows.add(null); // null placeholder
                        errorMsgs.add("배치 실행 오류 (행 특정 불가): " + errMsg);
                        log.error("[ExcelUpload] 배치 오류 (Row 추적 없음): {}", errMsg);
                    }
                }

            }

            if (batchTracker != null) batchTracker.remove(key);
            if (auditTracker != null) auditTracker.remove(key);
        }

        // Row-SQL may reference records created by the INSERT/UPDATE batches above.
        String rowSqlKey = "_ROW_SQL_STMT_";
        Object rowSqlBatch = psCache.get(rowSqlKey);
        if (rowSqlBatch instanceof Statement) {
            try {
                int[] updateCounts = ((Statement) rowSqlBatch).executeBatch();
                int zeroCount = 0;
                for (int updateCount : updateCounts) {
                    if (updateCount == 0) zeroCount++;
                }
                if (updateCounts.length > 0) {
                    log.info("[ExcelUpload] Row-SQL batch executed: {} statements, {} with zero affected rows",
                            updateCounts.length, zeroCount);
                }
            } catch (Throwable e) {
                log.error("[ExcelUpload] Row-SQL Statement 배치 실행 오류 [{}]: {}", rowSqlKey, e.getMessage());
                counters[1]++;
                List<org.apache.poi.ss.usermodel.Row> rows = batchTracker == null ? null : batchTracker.get(rowSqlKey);
                if (rows != null) errorRows.addAll(rows);
                errorMsgs.add("Row-SQL 배치 실행 오류: " + e.getMessage());
            } finally {
                if (batchTracker != null) batchTracker.remove(rowSqlKey);
                if (auditTracker != null) auditTracker.remove(rowSqlKey);
            }
        }
    }

    private void persistSuccessfulUpdateAudits(Connection conn, List<Map<String, Object>> audits,
            int[] updateCounts) throws UpdateAuditPersistenceException {
        if (audits == null || audits.isEmpty() || updateCounts == null) return;
        List<Map<String, Object>> successful = new ArrayList<>();
        int count = Math.min(audits.size(), updateCounts.length);
        for (int i = 0; i < count; i++) {
            int result = updateCounts[i];
            if (result != Statement.EXECUTE_FAILED && result != 0 && audits.get(i) != null) {
                successful.add(audits.get(i));
            }
        }
        if (successful.isEmpty()) return;
        try {
            repository.insertUpdateAudits(conn, successful);
            repository.insertEntityHistoryAudits(conn, successful);
        } catch (Exception e) {
            throw new UpdateAuditPersistenceException("업데이트 변경 이력 저장에 실패했습니다: " + e.getMessage(), e);
        }
    }

    private static final class UpdateAuditPersistenceException extends Exception {
        private UpdateAuditPersistenceException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public void closeCache(Map<String, Object> psCache) {
        for (Map.Entry<String, Object> entry : psCache.entrySet()) {
            Object obj = entry.getValue();
            if (obj instanceof PreparedStatement) try { ((PreparedStatement) obj).close(); } catch (Throwable ignore) {}
            else if (obj instanceof Statement)   try { ((Statement) obj).close();           } catch (Throwable ignore) {}
        }
        psCache.clear();
    }

    // =====================================================================
    // 4. SQL 생성 및 토큰 치환
    // =====================================================================

    public Object[] makeInsertSql(String tableName, Map<String, Object> data, Set<String> numericColumns) throws Exception {
        if (!isValidSqlIdentifier(tableName)) throw new Exception("Invalid target table name: " + tableName);
        StringBuilder columns = new StringBuilder(), values = new StringBuilder();
        List<String> params = new ArrayList<>();
        int i = 0;
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            String key = entry.getKey();
            if (!isValidSqlIdentifier(key)) throw new Exception("Invalid column name: " + key);
            String val = entry.getValue() == null ? "" : String.valueOf(entry.getValue());
            val = val.trim();
            if (val.isEmpty() && numericColumns != null && numericColumns.contains(key.toLowerCase())) val = "0";
            if (i++ > 0) { columns.append(","); values.append(","); }
            columns.append(key);
            values.append("?");
            params.add(val);
        }
        return new Object[]{ "INSERT INTO " + tableName + " (" + columns + ") VALUES (" + values + ")", params.toArray(new String[0]) };
    }

    /**
     * UPDATE 문과 바인딩 순서를 생성합니다.
     * UPSERT 키를 WHERE 조건으로 사용하고 나머지 컬럼을 SET 대상으로 삼습니다.
     * WHERE: upsertKeys 컬럼
     *
     * @return SQL 문자열과 파라미터 순서 목록을 담은 배열
     *         목록에는 SET 컬럼과 WHERE 컬럼이 순서대로 들어갑니다.
     */
    public Object[] makeUpdateSql(String tableName, Map<String, Object> data,
                                   List<String> upsertKeys, Set<String> numericColumns,
                                   boolean keepEmptyValues) throws Exception {
        if (!isValidSqlIdentifier(tableName)) throw new Exception("Invalid target table name: " + tableName);

        StringBuilder setSb = new StringBuilder();
        List<String> paramOrder = new ArrayList<>();

        // SET 절에는 UPSERT 키를 제외한 컬럼을 넣습니다.
        boolean firstSet = true;
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            String col = entry.getKey();
            if (upsertKeys.contains(col)) continue;     // WHERE 조건에 사용하는 UPSERT 키는 SET 절에서 제외합니다.
            if (!isValidSqlIdentifier(col)) throw new Exception("Invalid column: " + col);
            if (!firstSet) setSb.append(", ");
            if (keepEmptyValues) {
                setSb.append(col).append(" = COALESCE(?, ").append(col).append(")");
            } else {
                setSb.append(col).append(" = ?");
            }
            paramOrder.add(col);
            firstSet = false;
        }

        if (setSb.length() == 0) {
            throw new Exception("UPDATE 대상 SET 컬럼이 없습니다. upsert_keys 외에 매핑된 컬럼이 있어야 합니다.");
        }

        // UPSERT 키로 WHERE 절을 구성합니다.
        StringBuilder whereSb = new StringBuilder();
        for (int i = 0; i < upsertKeys.size(); i++) {
            String col = upsertKeys.get(i);
            if (!isValidSqlIdentifier(col)) throw new Exception("Invalid upsert key column: " + col);
            if (i > 0) whereSb.append(" AND ");
            whereSb.append(col).append(" = ?");
            paramOrder.add(col);  // WHERE 절 파라미터를 SET 절 파라미터 뒤에 추가합니다.
        }

        String sql = "UPDATE " + tableName + " SET " + setSb + " WHERE " + whereSb;
        return new Object[]{ sql, paramOrder };
    }

    public void executeSqlArray(Connection conn, List<?> sqlArray, String sqlType) throws Exception {
        if (sqlArray == null) return;
        try (Statement stmt = conn.createStatement()) {
            for (Object obj : sqlArray) {
                Map<?, ?> sqlObj = (Map<?, ?>) obj;
                String sql = (String) sqlObj.get("sql");
                if (sql != null && !sql.trim().isEmpty()) {
                    String trimmedSql = sql.trim();
                    if (!trimmedSql.startsWith("--")) {
                        log.info("[ExcelUpload] {} 실행: {}", sqlType, trimmedSql);
                        logPlainSql(trimmedSql);
                        stmt.execute(trimmedSql);
                    }
                }
            }
        }
    }

    public String replaceTokens(String sql, Map<String, String> tokens) {
        if (sql == null) return "";
        String out = sql;
        if (tokens != null) {
            for (Map.Entry<String, String> entry : tokens.entrySet()) {
                out = out.replace("${" + entry.getKey() + "}", entry.getValue() == null ? "" : entry.getValue());
            }
        }
        return out;
    }

    // =====================================================================
    // 5. 오류 리포트 생성
    // =====================================================================

    /**
     * DB 오류 메시지에서 첫 번째 오류 컬럼명을 반환합니다.
     * 여러 컬럼명이 필요하면 extractAllErrorColumnNames를 사용합니다.
     */
    public String extractErrorColumnName(String msg) {
        List<String> cols = extractAllErrorColumnNames(msg);
        return cols.isEmpty() ? null : cols.get(0);
    }

    /**
     * DB 오류 메시지에서 식별 가능한 오류 컬럼명을 추출합니다.
     *
     * 지원하는 오류 메시지 예시
     *   [MULTI_COL] col1:길이초과(...)|col2:NOT_NULL — 업로드 사전 검증에서 생성한 오류
     *   MySQL  - Column 'col' cannot be null
     *   MySQL  - Data too long for column 'col'
     *   MySQL  - Incorrect integer/datetime value: '...' for column 'col' at row N
     *   PostgreSQL - null value in column "col" of relation
     *   Oracle ORA-12899 - value too large for column "TBL"."COL"
     *   Oracle ORA-01400 / generic - column "col"
     */
    public List<String> extractAllErrorColumnNames(String msg) {
        if (msg == null) return Collections.emptyList();
        List<String> result = new ArrayList<>();

        // 사전 검증 오류의 [MULTI_COL] 목록에서 각 컬럼명을 추출합니다.
        if (msg.startsWith("[MULTI_COL]")) {
            String body = msg.substring("[MULTI_COL]".length()).trim();
            for (String part : body.split("\\|")) {
                String colPart = part.trim();
                int colon = colPart.indexOf(':');
                if (colon > 0) {
                    result.add(colPart.substring(0, colon).trim());
                }
            }
            if (!result.isEmpty()) return result;
        }

        java.util.regex.Matcher m;
        // MySQL: Column 'col' cannot be null
        m = java.util.regex.Pattern.compile("Column '([^']+)' cannot be null",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(msg);
        if (m.find()) { result.add(m.group(1)); return result; }
        // MySQL: Data too long for column 'col'
        m = java.util.regex.Pattern.compile("Data too long for column '([^']+)'",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(msg);
        if (m.find()) { result.add(m.group(1)); return result; }
        // MySQL: Incorrect ... value: '...' for column 'col' at row N
        m = java.util.regex.Pattern.compile("for column '([^']+)' at row",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(msg);
        if (m.find()) { result.add(m.group(1)); return result; }
        // PostgreSQL: null value in column "col"
        m = java.util.regex.Pattern.compile("null value in column \"([^\"]+)\"",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(msg);
        if (m.find()) { result.add(m.group(1)); return result; }
        // Oracle ORA-12899: value too large for column "TBL"."COL"
        m = java.util.regex.Pattern.compile("column \"[^\"]+\"\\.\"([^\"]+)\"",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(msg);
        if (m.find()) { result.add(m.group(1)); return result; }
        // Oracle/generic: column "col"
        m = java.util.regex.Pattern.compile("column \"([^\"]+)\"",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(msg);
        if (m.find()) { result.add(m.group(1)); return result; }
        // Generic fallback: column 'col'
        m = java.util.regex.Pattern.compile("[Cc]olumn '([^']+)'").matcher(msg);
        if (m.find()) { result.add(m.group(1)); return result; }

        return result;
    }

    /**
     * 시스템 오류 메시지를 사용자가 읽을 수 있는 안내로 바꿉니다.
     * @return [0] 오류 원인 안내, [1] 해결 방법
     */
    public String[] translateErrorForReport(String msg) {
        if (msg == null || msg.trim().isEmpty()) {
            return new String[]{ "알 수 없는 오류", "관리자에게 문의해주세요." };
        }
        String friendly, solution;

        // 사전 검증의 [MULTI_COL] 오류를 컬럼별 길이 초과 및 필수값 누락으로 분류합니다.
        if (msg.startsWith("[MULTI_COL]")) {
            String body = msg.substring("[MULTI_COL]".length()).trim();
            StringBuilder detail = new StringBuilder();
            for (String part : body.split("\\|")) {
                String p = part.trim();
                int colon = p.indexOf(':');
                if (colon > 0) {
                    String col = p.substring(0, colon).trim();
                    String err = p.substring(colon + 1).trim();
                    if (detail.length() > 0) detail.append(" / ");
                    detail.append("[").append(col).append("] ").append(err);
                }
            }
            friendly = "입력 데이터 오류: " + detail;
            solution = "빨간 박스로 표시된 셀의 값을 확인하여 형식이나 길이를 맞춘 후 재업로드하세요.";
            return new String[]{ friendly, solution };
        }

        if (msg.contains("cannot be null") || msg.contains("NOT NULL constraint") || msg.contains("null value in column")) {
            friendly = "필수 항목(비워두면 안 되는 칸)이 비어 있습니다.";
            solution = "해당 행에 빈 칸이 있는지 확인하거나, 반드시 입력해야 하는 컬럼이 누락되지 않았는지 점검하세요.";
        } else if (msg.contains("Duplicate entry") || msg.contains("unique constraint") || msg.contains("ORA-00001") || msg.contains("duplicate key")) {
            friendly = "이미 등록된 중복 데이터입니다.";
            solution = "엑셀 파일 안에 같은 ID가 두 번 이상 있거나, 이미 시스템에 등록된 데이터와 겹칩니다.";
        } else if (msg.contains("Data too long") || msg.contains("value too large") || msg.contains("ORA-12899") || msg.contains("data would be truncated")) {
            friendly = "입력된 데이터가 허용 길이를 초과했습니다.";
            solution = "해당 셀의 값이 DB 컬럼에서 허용하는 최대 글자 수보다 깁니다. 내용을 줄여주세요.";
        } else if (msg.contains("Incorrect integer value") || msg.contains("invalid number") || msg.contains("ORA-01722") || msg.contains("invalid input syntax for type")) {
            friendly = "숫자 형식이 잘못되었습니다.";
            solution = "숫자만 입력해야 하는 칸에 문자나 특수기호가 포함되어 있는지 확인하세요.";
        } else if (msg.contains("Incorrect datetime value") || msg.contains("invalid date") || msg.contains("ORA-01858") || msg.contains("date/time field value out of range")) {
            friendly = "날짜 형식이 올바르지 않습니다.";
            solution = "날짜 칸의 형식이 시스템 요구 형식(예: yyyy-MM-dd)과 다릅니다. 엑셀에서 날짜 형식을 확인하세요.";
        } else if (msg.contains("foreign key constraint") || msg.contains("ORA-02291") || msg.contains("violates foreign key")) {
            friendly = "참조하는 상위 데이터가 존재하지 않습니다.";
            solution = "입력한 코드나 ID가 연결된 다른 테이블에 먼저 등록되어 있어야 합니다. 데이터 순서를 확인하세요.";
        } else if (msg.contains("SQL syntax") || msg.contains("bad SQL grammar") || msg.contains("ORA-00907")) {
            friendly = "설정된 SQL 구문에 오류가 있습니다.";
            solution = "관리자에게 Row-SQL 또는 Pre/Post-SQL 설정 점검을 요청하세요.";
        } else if (msg.contains("배치 선행 오류로 인해 취소")) {
            friendly = "동일 배치 내 다른 행의 오류로 인해 함께 취소되었습니다.";
            solution = "같은 묶음(배치)에서 앞선 행에 오류가 발생해 이 행도 처리되지 않았습니다. 오류 행을 먼저 수정 후 재업로드하세요.";
        } else if (msg.contains("SEQ_NOT_FOUND")) {
            friendly = "채번 시퀀스 설정을 찾을 수 없습니다.";
            solution = "관리자에게 시퀀스(SEQ) 설정 등록을 요청하세요.";
        } else if (msg.contains("Invalid table") || msg.contains("Invalid column") || msg.contains("ORA-00942")) {
            friendly = "매핑 설정이 잘못되었습니다. (테이블 또는 컬럼 없음)";
            solution = "관리자에게 컬럼 매핑 설정 확인을 요청하세요.";
        } else if (msg.contains("Connection") || msg.contains("timeout") || msg.contains("SocketException")) {
            friendly = "서버 연결이 끊어졌습니다.";
            solution = "네트워크 상태를 확인하거나 잠시 후 다시 시도하세요.";
        } else if (msg.contains("UPDATE 대상 SET 컬럼이 없습니다")) {
            friendly = "업데이트할 컬럼이 없습니다.";
            solution = "업데이트 키 컬럼 외에 최소 1개 이상의 매핑 컬럼이 필요합니다.";
        } else {
            friendly = "데이터 저장 중 오류가 발생했습니다.";
            solution = "하단 '시스템 오류 메시지'를 캡처하여 관리자에게 전달해주세요.";
        }
        return new String[]{ friendly, solution };
    }

    /**
     * 오류가 발생한 행으로 엑셀 리포트를 만들고 파일명을 반환합니다.
     *
     * 리포트는 원본 데이터에 오류 원인, 해결 방법, 시스템 메시지 열을 덧붙입니다.
     * 오류 컬럼은 원본 데이터 셀에 표시합니다.
     * [MULTI_COL] 오류가 여러 컬럼을 가리키면 해당 셀을 모두 강조합니다.
     */
    public String buildErrorReport(
            String jobId,
            org.apache.poi.ss.usermodel.Sheet sheet,
            int headerIdx,
            List<org.apache.poi.ss.usermodel.Row> errorRows,
            List<String> errorMsgs,
            Map<?, ?> allMaps
    ) {
        if (errorRows == null || errorRows.isEmpty()) return null;
        String errFileName = null;
        org.apache.poi.ss.usermodel.Workbook errWb = null;
        try {
            errWb = createNewXlsxWorkbook();
            org.apache.poi.ss.usermodel.Sheet errSheet = errWb.createSheet("오류_목록");

            // 헤더와 데이터, 행 번호에 적용할 셀 스타일을 준비합니다.
            org.apache.poi.ss.usermodel.CellStyle headerStyle     = createHeaderStyle(errWb, false);
            org.apache.poi.ss.usermodel.CellStyle metaHeaderStyle = createHeaderStyle(errWb, true);
            org.apache.poi.ss.usermodel.CellStyle wrapStyle       = createWrapStyle(errWb);
            org.apache.poi.ss.usermodel.CellStyle rowNumStyle     = createRowNumStyle(errWb);

            org.apache.poi.ss.usermodel.Row origHeaderRow = sheet.getRow(headerIdx);
            int lastCol = (origHeaderRow != null) ? origHeaderRow.getLastCellNum() : 0;

            // 오류 컬럼을 표시할 때 사용할 헤더명과 열 인덱스의 매핑을 만듭니다.
            Map<String, Integer> headerColMap = new java.util.HashMap<>();
            if (origHeaderRow != null) {
                for (int c = 0; c < lastCol; c++) {
                    org.apache.poi.ss.usermodel.Cell hc = origHeaderRow.getCell(c);
                    if (hc != null) {
                        String hn = getCellValue(hc).trim().toLowerCase();
                        if (!hn.isEmpty()) headerColMap.put(hn, c);
                    }
                }
            }

            // DB 컬럼명을 오류 리포트의 열 인덱스에 연결합니다.
// allMaps 구조는 { 별칭: { DB 컬럼명: 매핑 값 } }입니다.
// 리포트의 첫 열은 행 번호이므로 원본 엑셀 열 인덱스에 1을 더합니다.
Map<String, Integer> dbColToReportColIdx = new java.util.HashMap<>();
if (allMaps != null) {
    for (Map.Entry<?, ?> aliasEntry : allMaps.entrySet()) {
        Object aliasVal = aliasEntry.getValue();
        if (!(aliasVal instanceof Map)) continue;
        for (Map.Entry<?, ?> colEntry : ((Map<?, ?>) aliasVal).entrySet()) {
            String dbCol     = String.valueOf(colEntry.getKey()).trim().toLowerCase();
            String mappingVal = String.valueOf(colEntry.getValue()).trim();
            int excelColIdx  = -1;
            try {
                // 일반 매핑의 숫자는 원본 엑셀 열 인덱스입니다.
                excelColIdx = Integer.parseInt(mappingVal);
            } catch (NumberFormatException ignore) {
                // 치환 및 중복 방지 매핑에서는 토큰에서 원본 열 인덱스를 읽습니다.
                if (mappingVal.startsWith("_REPLACE_:") || mappingVal.startsWith("_UNIQUE_:")) {
                    try {
                        excelColIdx = Integer.parseInt(mappingVal.split(":", 3)[1]);
                    } catch (Throwable ig) {}
                }
                // 자동 채번이나 고정값 매핑에는 원본 엑셀 열이 없습니다.
            }
            if (excelColIdx >= 0) {
                dbColToReportColIdx.put(dbCol, excelColIdx + 1); // 첫 열은 행 번호이므로 원본 열 인덱스에 1을 더합니다.
            }
        }
    }
}

            // 빨간 테두리와 연한 빨간 배경으로 오류 셀을 강조합니다.
            org.apache.poi.ss.usermodel.CellStyle errorCellStyle = errWb.createCellStyle();
            try {
                // 굵은 글꼴과 진한 빨간색을 적용합니다.
                org.apache.poi.ss.usermodel.Font errFont = errWb.createFont();
                errFont.setBold(true);
                try { errFont.setColor(org.apache.poi.ss.usermodel.IndexedColors.DARK_RED.getIndex()); } catch (Throwable ignore) {}
                errorCellStyle.setFont(errFont);

                // 오류 셀 배경에 연한 빨간색(FFC8C8)을 적용합니다.
                try {
                    org.apache.poi.xssf.usermodel.XSSFCellStyle xStyle = (org.apache.poi.xssf.usermodel.XSSFCellStyle) errorCellStyle;
                    xStyle.setFillForegroundColor(new org.apache.poi.xssf.usermodel.XSSFColor(new byte[]{(byte)0xFF,(byte)0xC8,(byte)0xC8}, null));
                    xStyle.setFillPattern(org.apache.poi.ss.usermodel.FillPatternType.SOLID_FOREGROUND);
                } catch (Throwable ignore) {
                    errorCellStyle.setFillForegroundColor(org.apache.poi.ss.usermodel.IndexedColors.ROSE.getIndex());
                    errorCellStyle.setFillPattern(org.apache.poi.ss.usermodel.FillPatternType.SOLID_FOREGROUND);
                }

                // 셀의 네 변에 중간 굵기의 빨간 테두리를 적용합니다.
                try {
                    org.apache.poi.xssf.usermodel.XSSFCellStyle xStyle = (org.apache.poi.xssf.usermodel.XSSFCellStyle) errorCellStyle;
                    org.apache.poi.xssf.usermodel.XSSFColor red = new org.apache.poi.xssf.usermodel.XSSFColor(new byte[]{(byte)0xDC,(byte)0x14,(byte)0x3C}, null);
                    xStyle.setBorderTop(org.apache.poi.ss.usermodel.BorderStyle.MEDIUM);
                    xStyle.setBorderBottom(org.apache.poi.ss.usermodel.BorderStyle.MEDIUM);
                    xStyle.setBorderLeft(org.apache.poi.ss.usermodel.BorderStyle.MEDIUM);
                    xStyle.setBorderRight(org.apache.poi.ss.usermodel.BorderStyle.MEDIUM);
                    xStyle.setTopBorderColor(red);
                    xStyle.setBottomBorderColor(red);
                    xStyle.setLeftBorderColor(red);
                    xStyle.setRightBorderColor(red);
                } catch (Throwable ignore) {
                    errorCellStyle.setBorderTop(org.apache.poi.ss.usermodel.BorderStyle.MEDIUM);
                    errorCellStyle.setBorderBottom(org.apache.poi.ss.usermodel.BorderStyle.MEDIUM);
                    errorCellStyle.setBorderLeft(org.apache.poi.ss.usermodel.BorderStyle.MEDIUM);
                    errorCellStyle.setBorderRight(org.apache.poi.ss.usermodel.BorderStyle.MEDIUM);
                    errorCellStyle.setTopBorderColor(org.apache.poi.ss.usermodel.IndexedColors.RED.getIndex());
                    errorCellStyle.setBottomBorderColor(org.apache.poi.ss.usermodel.IndexedColors.RED.getIndex());
                    errorCellStyle.setLeftBorderColor(org.apache.poi.ss.usermodel.IndexedColors.RED.getIndex());
                    errorCellStyle.setRightBorderColor(org.apache.poi.ss.usermodel.IndexedColors.RED.getIndex());
                }

                errorCellStyle.setWrapText(true);
                errorCellStyle.setVerticalAlignment(org.apache.poi.ss.usermodel.VerticalAlignment.CENTER);
            } catch (Throwable ignore) {}

            // 오류 리포트의 헤더 구성을 정의합니다.
            // 인덱스 0은 원본 엑셀 행 번호입니다.
            // 인덱스 1부터 lastCol까지는 원본 데이터입니다.
            // lastCol + 1은 오류 원인 안내입니다.
            // lastCol + 2는 해결 방법입니다.
            // lastCol + 3은 시스템 오류 메시지입니다.
            int colFriendly = lastCol + 1;
            int colSolution = lastCol + 2;
            int colSystem   = lastCol + 3;

            org.apache.poi.ss.usermodel.Row newHeader = errSheet.createRow(0);
            newHeader.setHeightInPoints(40);

            org.apache.poi.ss.usermodel.Cell hRowNum = newHeader.createCell(0);
            hRowNum.setCellValue("엑셀\n행 번호");
            try { hRowNum.setCellStyle(metaHeaderStyle); } catch (Throwable ignore) {}

            for (int c = 0; c < lastCol; c++) {
                org.apache.poi.ss.usermodel.Cell oldCell = origHeaderRow != null ? origHeaderRow.getCell(c) : null;
                org.apache.poi.ss.usermodel.Cell newCell = newHeader.createCell(c + 1);
                if (oldCell != null) newCell.setCellValue(getCellValue(oldCell));
                try { newCell.setCellStyle(headerStyle); } catch (Throwable ignore) {}
            }

            org.apache.poi.ss.usermodel.Cell hFriendly = newHeader.createCell(colFriendly);
            hFriendly.setCellValue("오류 원인 (일반 안내)");
            try { hFriendly.setCellStyle(metaHeaderStyle); } catch (Throwable ignore) {}

            org.apache.poi.ss.usermodel.Cell hSolution = newHeader.createCell(colSolution);
            hSolution.setCellValue("해결 방법");
            try { hSolution.setCellStyle(metaHeaderStyle); } catch (Throwable ignore) {}

            org.apache.poi.ss.usermodel.Cell hSystem = newHeader.createCell(colSystem);
            hSystem.setCellValue("시스템 오류 메시지 (개발자용)");
            try { hSystem.setCellStyle(metaHeaderStyle); } catch (Throwable ignore) {}

            // 오류 행을 리포트에 기록합니다.
            for (int r = 0; r < errorRows.size(); r++) {
                org.apache.poi.ss.usermodel.Row oldRow = errorRows.get(r);
                org.apache.poi.ss.usermodel.Row newRow = errSheet.createRow(r + 1);
                newRow.setHeightInPoints(40);

                int lineNo = (oldRow != null) ? (oldRow.getRowNum() - headerIdx) : -1;
                org.apache.poi.ss.usermodel.Cell cellRowNum = newRow.createCell(0);
                cellRowNum.setCellValue(lineNo > 0 ? String.valueOf(lineNo) : "?");
                try { cellRowNum.setCellStyle(rowNumStyle); } catch (Throwable ignore) {}

                // 원본 엑셀 행의 데이터를 복사합니다.
                for (int c = 0; c < lastCol; c++) {
                    org.apache.poi.ss.usermodel.Cell oldCell = (oldRow != null) ? oldRow.getCell(c) : null;
                    org.apache.poi.ss.usermodel.Cell newCell = newRow.createCell(c + 1);
                    if (oldCell != null) newCell.setCellValue(getCellValue(oldCell));
                }

                String rawMsg = errorMsgs.get(r);

                // 오류가 있는 컬럼을 모두 찾아 해당 셀을 강조합니다.
   List<String> errColNames = extractAllErrorColumnNames(rawMsg);
for (String errColName : errColNames) {
    String key = errColName.toLowerCase();

    // 먼저 DB 컬럼명으로 리포트의 열 인덱스를 찾습니다.
    Integer reportColIdx = dbColToReportColIdx.get(key);

    // 컬럼 매핑이 없으면 원본 엑셀의 헤더명으로 찾습니다.
    if (reportColIdx == null) {
        Integer hIdx = headerColMap.get(key);
        if (hIdx != null) reportColIdx = hIdx + 1; // 첫 열은 행 번호이므로 헤더 인덱스에 1을 더합니다.
    }

    if (reportColIdx != null && reportColIdx >= 1 && reportColIdx <= lastCol) {
        org.apache.poi.ss.usermodel.Cell errCell = newRow.getCell(reportColIdx);
        if (errCell == null) errCell = newRow.createCell(reportColIdx);
        try { errCell.setCellStyle(errorCellStyle); } catch (Throwable ignore) {}
    }
}

                // 오류 원인, 해결 방법, 시스템 메시지를 기록합니다.
                String[] translated = translateErrorForReport(rawMsg);

                org.apache.poi.ss.usermodel.Cell cellFriendly = newRow.createCell(colFriendly);
                cellFriendly.setCellValue(translated[0]);
                try { cellFriendly.setCellStyle(wrapStyle); } catch (Throwable ignore) {}

                org.apache.poi.ss.usermodel.Cell cellSolution = newRow.createCell(colSolution);
                cellSolution.setCellValue(translated[1]);
                try { cellSolution.setCellStyle(wrapStyle); } catch (Throwable ignore) {}

                org.apache.poi.ss.usermodel.Cell cellSystem = newRow.createCell(colSystem);
                cellSystem.setCellValue(rawMsg != null ? rawMsg : "");
                try { cellSystem.setCellStyle(wrapStyle); } catch (Throwable ignore) {}
            }

            // 리포트 항목에 맞춰 열 너비를 조정합니다.
            errSheet.setColumnWidth(0, 14 * 256);                       // 엑셀 행 번호
            for (int c = 1; c <= lastCol; c++) errSheet.setColumnWidth(c, 20 * 256); // 원본 데이터
            errSheet.setColumnWidth(colFriendly, 45 * 256);             // 오류 원인
            errSheet.setColumnWidth(colSolution, 55 * 256);             // 해결 방법
            errSheet.setColumnWidth(colSystem,   65 * 256);             // 시스템 오류 메시지

            errFileName = "ERR_" + (jobId != null ? jobId : UUID.randomUUID().toString()) + ".xlsx";
            java.io.File errFile = new java.io.File(getSampleFileDir(), errFileName);
            try (FileOutputStream errFos = new FileOutputStream(errFile)) { errWb.write(errFos); }
            log.info("[ExcelUpload] 오류 리포트 생성 완료: {}", errFileName);

        } catch (Exception e) {
            log.error("[ExcelUpload] 오류 리포트 생성 실패: {}", e.getMessage(), e);
        } finally {
            closeWorkbook(errWb);
        }
        return errFileName;
    }

    // =====================================================================
    // 6. JSON 파싱
    // =====================================================================

    public Object parseJson(String jsonStr) throws Exception {
        if (jsonStr == null || jsonStr.trim().isEmpty()) throw new Exception("JSON 문자열이 비어있습니다.");
        jsonStr = jsonStr.trim();
        try {
            Class<?> mapperClass = Class.forName("com.fasterxml.jackson.databind.ObjectMapper");
            Object mapper = mapperClass.getDeclaredConstructor().newInstance();
            if (jsonStr.startsWith("[")) return mapperClass.getMethod("readValue", String.class, Class.class).invoke(mapper, jsonStr, List.class);
            else return mapperClass.getMethod("readValue", String.class, Class.class).invoke(mapper, jsonStr, Map.class);
        } catch (Throwable ignore) {}
        try {
            Class<?> semClass = Class.forName("javax.script.ScriptEngineManager");
            Object mgr = semClass.getDeclaredConstructor().newInstance();
            Object engine = semClass.getMethod("getEngineByName", String.class).invoke(mgr, "javascript");
            if (engine != null) {
                Class<?> seClass = Class.forName("javax.script.ScriptEngine");
                Object jsResult = seClass.getMethod("eval", String.class).invoke(engine, "var _r=(" + jsonStr + "); JSON.stringify(_r);");
                if (jsResult != null) return new LiteJsonParser(jsResult.toString().trim()).parse();
            }
        } catch (Throwable ignore) {}
        return new LiteJsonParser(jsonStr).parse();
    }

    /** Jackson과 Nashorn을 사용할 수 없는 환경을 위한 경량 JSON 파서입니다. */
    public static class LiteJsonParser {
        private int pos = 0;
        private final String s;
        public LiteJsonParser(String s) { this.s = s; }
        public Object parse() throws Exception { pos = 0; return parseLiteValue(s.trim()); }

        private Object parseLiteValue(String str) throws Exception {
            skipWs();
            if (pos >= str.length()) throw new Exception("JSON parse error: invalid state");
            char c = str.charAt(pos);
            if (c == '{') return parseLiteObject();
            if (c == '[') return parseLiteArray();
            if (c == '"') return parseLiteString();
            if (c == 't') { pos += 4; return Boolean.TRUE; }
            if (c == 'f') { pos += 5; return Boolean.FALSE; }
            if (c == 'n') { pos += 4; return null; }
            return parseLiteNumber();
        }
        private Map<String, Object> parseLiteObject() throws Exception {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            pos++; skipWs();
            if (s.charAt(pos) == '}') { pos++; return m; }
            while (pos < s.length()) {
                skipWs();
                String key = parseLiteString(); skipWs();
                if (s.charAt(pos) != ':') throw new Exception("':' 기대");
                pos++;
                Object val = parseLiteValue(s); m.put(key, val); skipWs();
                char ch = s.charAt(pos);
                if (ch == '}') { pos++; return m; }
                if (ch == ',') { pos++; continue; }
                throw new Exception("',' 또는 '}' 기대");
            }
            throw new Exception("JSON Object 닫히지 않음");
        }
        private List<Object> parseLiteArray() throws Exception {
            List<Object> l = new ArrayList<>();
            pos++; skipWs();
            if (s.charAt(pos) == ']') { pos++; return l; }
            while (pos < s.length()) {
                l.add(parseLiteValue(s)); skipWs();
                char ch = s.charAt(pos);
                if (ch == ']') { pos++; return l; }
                if (ch == ',') { pos++; continue; }
                throw new Exception("',' 또는 ']' 기대");
            }
            throw new Exception("JSON Array 닫히지 않음");
        }
        private String parseLiteString() throws Exception {
            if (s.charAt(pos) != '"') throw new Exception("'\"' 기대");
            pos++;
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    char e = s.charAt(pos++);
                    if (e == '"') sb.append('"');
                    else if (e == '\\') sb.append('\\');
                    else if (e == 'n') sb.append('\n');
                    else if (e == 'r') sb.append('\r');
                    else if (e == 't') sb.append('\t');
                    else sb.append(e);
                } else { sb.append(c); }
            }
            throw new Exception("JSON String 닫히지 않음");
        }
        private Number parseLiteNumber() {
            int start = pos;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (Character.isDigit(c) || c == '.' || c == '-' || c == '+' || c == 'e' || c == 'E') pos++;
                else break;
            }
            String numStr = s.substring(start, pos);
            try { return Long.parseLong(numStr); } catch (NumberFormatException e) {}
            try { return Double.parseDouble(numStr); } catch (NumberFormatException e) {}
            return 0;
        }
        private void skipWs() { while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++; }
    }

    // =====================================================================
    // 7. 공통 문자열 유틸리티
    // =====================================================================

    public String decodeSafeBase64(String encoded) {
        if (encoded == null || encoded.trim().isEmpty() || "null".equals(encoded) || "undefined".equals(encoded)) return "";
        try {
            Class<?> clazz = Class.forName("java.util.Base64");
            Object decoder = clazz.getMethod("getDecoder").invoke(null);
            byte[] decodedBytes = (byte[]) decoder.getClass().getMethod("decode", String.class).invoke(decoder, encoded);
            return new String(decodedBytes, "UTF-8");
        } catch (Throwable e) {}
        try {
            Class<?> clazz = Class.forName("org.apache.commons.codec.binary.Base64");
            byte[] decodedBytes = (byte[]) clazz.getMethod("decodeBase64", String.class).invoke(null, encoded);
            return new String(decodedBytes, "UTF-8");
        } catch (Throwable e) {}
        return "";
    }

    public boolean isValidSqlIdentifier(String s) {
        if (s == null || s.trim().isEmpty()) return false;
        return s.matches("^[a-zA-Z0-9_.]+$");
    }

    public int countDataRows(org.apache.poi.ss.usermodel.Sheet sheet, int headerIdx) {
        if (sheet == null) return 0;
        int startRow = Math.max(headerIdx + 1, 0);
        int count = 0;
        for (int rowIdx = startRow; rowIdx <= sheet.getLastRowNum(); rowIdx++) {
            org.apache.poi.ss.usermodel.Row row = sheet.getRow(rowIdx);
            if (hasAnyCellValue(row)) count++;
        }
        return count;
    }

    public boolean hasAnyCellValue(org.apache.poi.ss.usermodel.Row row) {
        if (row == null || row.getLastCellNum() <= 0) return false;
        for (int ci = 0; ci < row.getLastCellNum(); ci++) {
            if (!getCellValue(row.getCell(ci)).trim().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    public String restore(String s) {
        if (s == null) return "";
        return s.replace("&quot;", "\"").replace("&#34;", "\"")
                .replace("&lt;", "<").replace("&#60;", "<")
                .replace("&gt;", ">").replace("&#62;", ">")
                .replace("&amp;", "&").replace("&#38;", "&")
                .replace("&#39;", "'").replace("&apos;", "'");
    }

    public byte[] readStreamToBytes(InputStream is) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
        return baos.toByteArray();
    }

    public String getSampleFileDir() throws Exception {
        String dirPath = "/app/data/attach/loader";
        // String dirPath = "/Users/leejunhyuk/apps/egene/app/data/attach/loader";
        java.io.File dir = new java.io.File(dirPath);
        if (!dir.exists()) {
            if (!dir.mkdirs()) throw new Exception("업로드 폴더를 생성할 권한이 없습니다: " + dir.getAbsolutePath());
        }
        return dirPath;
    }

    // =====================================================================
    // 8. 오류 리포트 셀 스타일
    // =====================================================================

    private org.apache.poi.ss.usermodel.CellStyle createHeaderStyle(org.apache.poi.ss.usermodel.Workbook wb, boolean isMeta) {
        try {
            org.apache.poi.ss.usermodel.CellStyle style = wb.createCellStyle();
            org.apache.poi.ss.usermodel.Font font = wb.createFont();

            try { font.getClass().getMethod("setBold", boolean.class).invoke(font, true); }
            catch (Throwable e1) {
                try { font.getClass().getMethod("setBoldweight", short.class).invoke(font, (short) 700); }
                catch (Throwable e2) {}
            }
            style.setFont(font);

            try {
                Class<?> haClass = Class.forName("org.apache.poi.ss.usermodel.HorizontalAlignment");
                Object center = Enum.valueOf((Class<Enum>) haClass, "CENTER");
                style.getClass().getMethod("setAlignment", haClass).invoke(style, center);
            } catch (Throwable e1) {
                try { style.getClass().getMethod("setAlignment", short.class).invoke(style, (short) 2); }
                catch (Throwable e2) {}
            }

            try {
                Class<?> vaClass = Class.forName("org.apache.poi.ss.usermodel.VerticalAlignment");
                Object center = Enum.valueOf((Class<Enum>) vaClass, "CENTER");
                style.getClass().getMethod("setVerticalAlignment", vaClass).invoke(style, center);
            } catch (Throwable e1) {
                try { style.getClass().getMethod("setVerticalAlignment", short.class).invoke(style, (short) 1); }
                catch (Throwable e2) {}
            }

            style.setWrapText(true);

            style.setFillForegroundColor(isMeta
                ? org.apache.poi.ss.usermodel.IndexedColors.LIGHT_ORANGE.getIndex()
                : org.apache.poi.ss.usermodel.IndexedColors.GREY_25_PERCENT.getIndex());
            try {
                Class<?> fpClass = Class.forName("org.apache.poi.ss.usermodel.FillPatternType");
                Object solid = Enum.valueOf((Class<Enum>) fpClass, "SOLID_FOREGROUND");
                style.getClass().getMethod("setFillPattern", fpClass).invoke(style, solid);
            } catch (Throwable e1) {
                try { style.getClass().getMethod("setFillPattern", short.class).invoke(style, (short) 1); }
                catch (Throwable e2) {}
            }

            return style;
        } catch (Throwable e) { return wb.createCellStyle(); }
    }

    private org.apache.poi.ss.usermodel.CellStyle createWrapStyle(org.apache.poi.ss.usermodel.Workbook wb) {
        try {
            org.apache.poi.ss.usermodel.CellStyle style = wb.createCellStyle();
            style.setWrapText(true);

            try {
                Class<?> vaClass = Class.forName("org.apache.poi.ss.usermodel.VerticalAlignment");
                Object top = Enum.valueOf((Class<Enum>) vaClass, "TOP");
                style.getClass().getMethod("setVerticalAlignment", vaClass).invoke(style, top);
            } catch (Throwable e1) {
                try { style.getClass().getMethod("setVerticalAlignment", short.class).invoke(style, (short) 0); }
                catch (Throwable e2) {}
            }

            return style;
        } catch (Throwable e) { return wb.createCellStyle(); }
    }

    private org.apache.poi.ss.usermodel.CellStyle createRowNumStyle(org.apache.poi.ss.usermodel.Workbook wb) {
        try {
            org.apache.poi.ss.usermodel.CellStyle style = wb.createCellStyle();

            try {
                Class<?> haClass = Class.forName("org.apache.poi.ss.usermodel.HorizontalAlignment");
                Object center = Enum.valueOf((Class<Enum>) haClass, "CENTER");
                style.getClass().getMethod("setAlignment", haClass).invoke(style, center);
            } catch (Throwable e1) {
                try { style.getClass().getMethod("setAlignment", short.class).invoke(style, (short) 2); }
                catch (Throwable e2) {}
            }

            try {
                Class<?> vaClass = Class.forName("org.apache.poi.ss.usermodel.VerticalAlignment");
                Object center = Enum.valueOf((Class<Enum>) vaClass, "CENTER");
                style.getClass().getMethod("setVerticalAlignment", vaClass).invoke(style, center);
            } catch (Throwable e1) {
                try { style.getClass().getMethod("setVerticalAlignment", short.class).invoke(style, (short) 1); }
                catch (Throwable e2) {}
            }

            return style;
        } catch (Throwable e) { return wb.createCellStyle(); }
    }
}
