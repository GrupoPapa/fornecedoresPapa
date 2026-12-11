package br.com.grupopapa.cfp.bi;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Leitura das verbas de fornecedor no WinThor - porta Java do painel de verbas do Portal Grupo Papa
 * (verbas_painel_service.py). SOMENTE LEITURA.
 *
 *  PCVERBA      cabecalho da verba (1801)
 *  PCAPLICVERBA aplicacoes (1831 / 1806 / 1807 / 561). VLAPLIC negativo = estorno.
 *               Quem aplicou: CODFUNCREBAIXA (nao CODFUNC).
 *  PCMOVCRFOR   conta corrente do fornecedor: TIPO 'D' = verba gerada (soma),
 *               TIPO 'C' = baixa/recebimento (subtrai). SALDO A RECEBER = D - C (confere com a 1809).
 *  PCPEDVERBA   vinculo verba x pedido de compra (pagamento em mercadoria)
 *
 * As colunas variam entre versoes do WinThor: sao descobertas em ALL_TAB_COLUMNS e so entram no
 * SELECT se existirem (coluna ausente vira NULL, em vez de ORA-00904). ROWNUM em vez de FETCH FIRST (11g).
 */
@Repository
public class VerbaPainelRepository {

    private static final Logger log = LoggerFactory.getLogger(VerbaPainelRepository.class);
    public static final int LIMITE_LINHAS = 3000;

    private final JdbcTemplate jdbc;
    private final Map<String, Set<String>> cacheColunas = new ConcurrentHashMap<>();

    public VerbaPainelRepository(@Qualifier("erpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Set<String> colunas(String tabela) {
        return cacheColunas.computeIfAbsent(tabela.toUpperCase(), t -> {
            try {
                return new HashSet<>(jdbc.queryForList(
                        "SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS WHERE TABLE_NAME = ?", String.class, t));
            } catch (DataAccessException e) {
                log.warn("[VERBAS] Falha ao inspecionar {}: {}", t, e.getMostSpecificCause().getMessage());
                return Set.of();
            }
        });
    }

    private static String primeira(Set<String> cols, String... candidatas) {
        for (String c : candidatas) if (cols.contains(c)) return c;
        return null;
    }

    private String montarSql() {
        Set<String> cV = colunas("PCVERBA"), cA = colunas("PCAPLICVERBA"), cM = colunas("PCMOVCRFOR"),
                cC = colunas("PCCONTA"), cT = colunas("PCTIPOVERBA"), cP = colunas("PCPEDVERBA");
        List<String> campos = new ArrayList<>(List.of("V.NUMVERBA", "V.CODFILIAL", "V.CODFORNEC", "F.FORNECEDOR"));
        for (String c : List.of("CODCONTA", "VALOR", "DTEMISSAO", "DTVENC", "DTCANCEL", "DTAPURACAO", "CODTIPOVERBA",
                "FORMAPGTO", "ORIGEM", "CODCOMPRADOR", "ROTINALANC", "NUMPED", "NUMTRANSENT", "REFERENCIA",
                "REFERENCIA1", "VERBAREBCMVAPURAR")) {
            campos.add(cV.contains(c) ? "V." + c + " AS " + c : "NULL AS " + c);
        }
        List<String> joins = new ArrayList<>();
        String colConta = primeira(cC, "CONTA", "DESCRICAO");
        if (colConta != null) {
            campos.add("CT." + colConta + " AS CONTA_DESCRICAO");
            joins.add("LEFT JOIN PCCONTA CT ON CT.CODCONTA = V.CODCONTA");
        } else {
            campos.add("NULL AS CONTA_DESCRICAO");
        }
        String colTipo = primeira(cT, "DESCRICAO", "TIPOVERBA", "NOME");
        if (colTipo != null && cT.contains("CODTIPOVERBA")) {
            campos.add("TV." + colTipo + " AS TIPOVERBA_DESCRICAO");
            joins.add("LEFT JOIN PCTIPOVERBA TV ON TV.CODTIPOVERBA = V.CODTIPOVERBA");
        } else {
            campos.add("NULL AS TIPOVERBA_DESCRICAO");
        }

        String colVl = primeira(cA, "VLAPLIC", "VLRAPLIC", "VALOR");
        String colDtA = primeira(cA, "DTAPLIC", "DTAPLICACAO", "DATA", "DTMOV");
        if (colVl != null) {
            joins.add("LEFT JOIN (SELECT NUMVERBA, SUM(NVL(" + colVl + ",0)) VLAPLICADO, COUNT(*) QTAPLICACOES, "
                    + (colDtA != null ? "MAX(" + colDtA + ")" : "CAST(NULL AS DATE)") + " DTULTAPLIC"
                    + " FROM PCAPLICVERBA GROUP BY NUMVERBA) AP ON AP.NUMVERBA = V.NUMVERBA");
            campos.addAll(List.of("NVL(AP.VLAPLICADO,0) AS VLAPLICADO", "NVL(AP.QTAPLICACOES,0) AS QTAPLICACOES",
                    "AP.DTULTAPLIC"));
        } else {
            campos.addAll(List.of("0 AS VLAPLICADO", "0 AS QTAPLICACOES", "NULL AS DTULTAPLIC"));
        }

        String colDtM = primeira(cM, "DTMOV", "DATA", "DTLANC");
        joins.add("LEFT JOIN (SELECT NUMVERBA,"
                + " SUM(CASE WHEN TIPO = 'D' THEN NVL(VALOR,0) ELSE 0 END) VLDEBITO,"
                + " SUM(CASE WHEN TIPO = 'C' THEN NVL(VALOR,0) ELSE 0 END) VLBAIXADO,"
                + " COUNT(CASE WHEN TIPO = 'C' THEN 1 END) QTBAIXAS, "
                + (colDtM != null ? "MAX(CASE WHEN TIPO = 'C' THEN " + colDtM + " END)" : "CAST(NULL AS DATE)") + " DTULTBAIXA"
                + " FROM PCMOVCRFOR WHERE NUMVERBA > 0 GROUP BY NUMVERBA) MV ON MV.NUMVERBA = V.NUMVERBA");
        campos.addAll(List.of("NVL(MV.VLDEBITO,0) AS VLDEBITO", "NVL(MV.VLBAIXADO,0) AS VLBAIXADO",
                "NVL(MV.QTBAIXAS,0) AS QTBAIXAS", "MV.DTULTBAIXA"));

        campos.add(cP.contains("NUMVERBA") && cP.contains("NUMPED")
                ? "(SELECT COUNT(*) FROM PCPEDVERBA PV WHERE PV.NUMVERBA = V.NUMVERBA) AS QTPEDIDOS_VINC"
                : "0 AS QTPEDIDOS_VINC");

        return "SELECT " + String.join(", ", campos)
                + " FROM PCVERBA V JOIN PCFORNEC F ON F.CODFORNEC = V.CODFORNEC "
                + String.join(" ", joins)
                + " WHERE V.DTEMISSAO >= ? AND V.DTEMISSAO < ?"
                + (cV.contains("DTCANCEL") ? " AND V.DTCANCEL IS NULL" : "");
    }

    /**
     * Verbas emitidas no periodo (limite final inclusivo). codFornecGrupo != null: so o grupo desse
     * fornecedor (CODFORNECPRINC resolvido a partir de qualquer codigo dele).
     */
    public List<Map<String, Object>> buscar(LocalDate inicio, LocalDate fim, Long codFornecGrupo) {
        List<Object> p = new ArrayList<>();
        p.add(Timestamp.valueOf(inicio.atStartOfDay()));
        p.add(Timestamp.valueOf(fim.plusDays(1).atStartOfDay()));   // exclusivo: pega o ultimo dia inteiro
        String sql = montarSql();
        if (codFornecGrupo != null) {
            sql += " AND NVL(F.CODFORNECPRINC, F.CODFORNEC) = "
                    + "(SELECT NVL(CODFORNECPRINC, CODFORNEC) FROM PCFORNEC WHERE CODFORNEC = ?)";
            p.add(codFornecGrupo);
        }
        sql = "SELECT * FROM (" + sql + " ORDER BY V.DTEMISSAO DESC, V.NUMVERBA DESC) WHERE ROWNUM <= " + LIMITE_LINHAS;
        return jdbc.queryForList(sql, p.toArray());
    }

    /** Fornecedor (codigo) da verba, para conferir se pertence ao grupo de quem pede o detalhe. */
    public Long codFornecDaVerba(long numVerba) {
        List<Long> r = jdbc.queryForList("SELECT CODFORNEC FROM PCVERBA WHERE NUMVERBA = ?", Long.class, numVerba);
        return r.isEmpty() ? null : r.get(0);
    }

    public boolean mesmoGrupo(long codA, long codB) {
        Integer n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM PCFORNEC A, PCFORNEC B
                 WHERE A.CODFORNEC = ? AND B.CODFORNEC = ?
                   AND NVL(A.CODFORNECPRINC, A.CODFORNEC) = NVL(B.CODFORNECPRINC, B.CODFORNEC)""",
                Integer.class, codA, codB);
        return n != null && n > 0;
    }

    /**
     * Drill-down: aplicacoes, movimentos da conta corrente e trilha de auditoria PCLOGVERBA.
     * interno = false (fornecedor): sem auditoria e sem matricula/nome de funcionario da PMC.
     */
    public Map<String, Object> detalhe(long numVerba, boolean interno) {
        boolean comAuditoria = interno;
        Set<String> cE = colunas("PCEMPR");
        String nomeE = primeira(cE, "NOME", "NOMECOMPLETO", "NOMEFUNC");
        boolean temEmpr = interno && nomeE != null && cE.contains("MATRICULA");
        Map<String, Object> r = new LinkedHashMap<>();

        Set<String> cA = colunas("PCAPLICVERBA");
        List<String> colsA = new ArrayList<>();
        for (String c : List.of("CODFILIAL", "CODCONTA", "VLAPLIC", "DTAPLIC", "REBAIXACUSTO", "CODPROD", "NUMPED",
                "NUMTRANSVENDA", "QT", "OBS1", "OBS2", "OBS", "ROTINA", "CODFUNCREBAIXA")) {
            if (cA.contains(c) && (interno || !c.startsWith("CODFUNC"))) colsA.add("A." + c);
        }
        r.put("aplicacoes", List.of());
        if (!colsA.isEmpty()) {
            String funcA = primeira(cA, "CODFUNCREBAIXA", "CODFUNC", "CODFUNCAPLIC", "MATRICULA");
            String extra = "", join = "";
            if (funcA != null && temEmpr) {
                extra = ", E." + nomeE + " AS USUARIO";
                join = " LEFT JOIN PCEMPR E ON E.MATRICULA = A." + funcA;
            }
            r.put("aplicacoes", jdbc.queryForList("SELECT " + String.join(", ", colsA) + extra
                    + " FROM PCAPLICVERBA A" + join + " WHERE A.NUMVERBA = ?"
                    + (cA.contains("DTAPLIC") ? " ORDER BY A.DTAPLIC" : ""), numVerba));
        }

        Set<String> cM = colunas("PCMOVCRFOR");
        List<String> colsM = new ArrayList<>();
        for (String c : List.of("CODFILIAL", "TIPO", "VALOR", "DTMOV", "HISTORICO", "CODCONTA", "NUMTRANS", "CODBANCO",
                "OBS", "ROTINA", "CODFUNC")) {
            if (cM.contains(c) && (interno || !c.startsWith("CODFUNC"))) colsM.add("M." + c);
        }
        r.put("movimentos", List.of());
        if (!colsM.isEmpty()) {
            String extra = "", join = "";
            if (cM.contains("CODFUNC") && temEmpr) {
                extra = ", E." + nomeE + " AS USUARIO";
                join = " LEFT JOIN PCEMPR E ON E.MATRICULA = M.CODFUNC";
            }
            r.put("movimentos", jdbc.queryForList("SELECT " + String.join(", ", colsM) + extra
                    + " FROM PCMOVCRFOR M" + join + " WHERE M.NUMVERBA = ?"
                    + (cM.contains("DTMOV") ? " ORDER BY M.DTMOV" : ""), numVerba));
        }

        r.put("logs", List.of());
        if (comAuditoria) {
            Set<String> cL = colunas("PCLOGVERBA");
            List<String> colsL = new ArrayList<>();
            for (String c : List.of("DATAINCLUSAO", "ROTINA", "SITUACAO", "OBJETOALTERADO", "USUARIO", "MAQUINA",
                    "TABELA", "CODFILIAL")) {
                if (cL.contains(c)) colsL.add(c);
            }
            if (!colsL.isEmpty() && cL.contains("NUMVERBA")) {
                r.put("logs", jdbc.queryForList("SELECT " + String.join(", ", colsL) + " FROM PCLOGVERBA WHERE NUMVERBA = ?"
                        + (cL.contains("DATAINCLUSAO") ? " ORDER BY DATAINCLUSAO" : ""), numVerba));
            }
        }
        return r;
    }
}
