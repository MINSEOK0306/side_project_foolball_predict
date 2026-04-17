package com.sportsdata.prediction.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sportsdata.prediction.entity.Match;
import com.sportsdata.prediction.entity.Match.MatchStatus;
import com.sportsdata.prediction.entity.MatchEvent;
import com.sportsdata.prediction.entity.ProbabilitySnapshot;
import com.sportsdata.prediction.entity.MatchPredictionDaily;
import com.sportsdata.prediction.repository.MatchEventRepository;
import com.sportsdata.prediction.repository.MatchPredictionDailyRepository;
import com.sportsdata.prediction.repository.MatchRepository;
import com.sportsdata.prediction.repository.ProbabilitySnapshotRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.stream.Collectors;
import java.util.Iterator;

/**
 * 서버 시작 시 all_matches.json 을 읽어 DB를 시드합니다.
 *
 * all_matches.json 스키마(football-data.co.uk CSV 파싱 결과):
 *   league, season, homeTeam, awayTeam, matchDate(yyyy-MM-dd)
 *   homeScore, awayScore, result(H/D/A)
 *   homeShots, awayShots, homeShotsOnTarget, awayShotsOnTarget
 *   homeYellow, awayYellow, homeRed, awayRed
 *
 * 이 클래스는 부족한 지표들을 베이즈/포아송 기반으로 생성합니다:
 *   - xG (유효슈팅 기반 추정)
 *   - 코너킥, 파울, 태클, 인터셉트
 *   - 10분 단위 점유율 타임라인
 *   - 10분 단위 누적 xG 타임라인
 *   - 선수별 지표 (팀 풀에서 생성)
 *   - 확률 스냅샷 (0,15,30,45,60,75,90분)
 *   - 경기장, 관중, 배당률
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DataInitializer implements ApplicationRunner {

    private final MatchRepository                matchRepo;
    private final MatchEventRepository           eventRepo;
    private final ProbabilitySnapshotRepository  snapshotRepo;
    private final MatchPredictionDailyRepository dailyRepo;
    private final BayesianService                bayesian;

    private final ObjectMapper om = new ObjectMapper();
    private final Random       rngGlobal = new Random(42L);

    @Value("${football.data.path:../python/data}")
    private String dataPath;

    // ── 스냅샷 시간 포인트 ─────────────────────────────────────────────
    private static final int[] SNAP_MINUTES = {0, 15, 30, 45, 60, 75, 90};

    // ── 리그 평균 ─────────────────────────────────────────────────────
    private static final Map<String, Double> LEAGUE_AVG = Map.of(
        "EPL",        1.38,
        "BUNDESLIGA", 1.55,
        "SERIEA",     1.40,
        "LALIGA",     1.33,
        "UCL",        1.45
    );

    // ── 팀명 별칭 (all_matches.json ↔ 선수풀 키 정규화) ──────────────
    private static final Map<String, String> TEAM_ALIASES;
    static {
        TEAM_ALIASES = new HashMap<>();
        TEAM_ALIASES.put("Nott'm Forest",          "Nottm Forest");
        TEAM_ALIASES.put("Tottenham Hotspur",       "Tottenham");
        TEAM_ALIASES.put("Brighton & Hove Albion",  "Brighton");
        TEAM_ALIASES.put("Wolverhampton Wanderers", "Wolves");
        TEAM_ALIASES.put("Internazionale",          "Inter Milan");
        TEAM_ALIASES.put("Inter",                   "Inter Milan");
        TEAM_ALIASES.put("Athletic Club",           "Athletic Bilbao");
        TEAM_ALIASES.put("Atletico de Madrid",      "Atletico Madrid");
        TEAM_ALIASES.put("Atletico",                "Atletico Madrid");
        TEAM_ALIASES.put("Leicester City",          "Leicester");
        TEAM_ALIASES.put("West Ham United",         "West Ham");
        TEAM_ALIASES.put("Man City",                "Man City");
        TEAM_ALIASES.put("Man United",              "Man United");
        TEAM_ALIASES.put("Manchester City",         "Man City");
        TEAM_ALIASES.put("Manchester United",       "Man United");
        TEAM_ALIASES.put("Sheffield United",        "Sheffield Utd");
        TEAM_ALIASES.put("Newcastle United",        "Newcastle");
        // ESPN 팀명 매핑
        TEAM_ALIASES.put("Nottingham Forest",       "Nottm Forest");
        TEAM_ALIASES.put("AFC Bournemouth",         "Bournemouth");
        TEAM_ALIASES.put("Leeds United",            "Leeds");
        TEAM_ALIASES.put("Burnley",                 "Burnley");
        TEAM_ALIASES.put("Sunderland",              "Sunderland");
        TEAM_ALIASES.put("Crystal Palace",          "Crystal Palace");
        TEAM_ALIASES.put("Brentford",               "Brentford");
        TEAM_ALIASES.put("Fulham",                  "Fulham");
        TEAM_ALIASES.put("Everton",                 "Everton");
        // Bundesliga aliases
        TEAM_ALIASES.put("Mainz",                   "Mainz 05");
        TEAM_ALIASES.put("1. FSV Mainz 05",         "Mainz 05");
        TEAM_ALIASES.put("1. FC Union Berlin",      "Union Berlin");
        TEAM_ALIASES.put("FC Augsburg",             "Augsburg");
        TEAM_ALIASES.put("1. FC Heidenheim 1846",   "Heidenheim");
        TEAM_ALIASES.put("TSG Hoffenheim",          "Hoffenheim");
        TEAM_ALIASES.put("SV Werder Bremen",        "Werder Bremen");
        // Serie A aliases
        TEAM_ALIASES.put("ACF Fiorentina",          "Fiorentina");
        TEAM_ALIASES.put("Torino FC",               "Torino");
        TEAM_ALIASES.put("Hellas Verona",           "Hellas Verona");
        TEAM_ALIASES.put("US Sassuolo",             "Sassuolo");
        TEAM_ALIASES.put("AC Monza",                "Monza");
        TEAM_ALIASES.put("Venezia FC",              "Venezia");
        TEAM_ALIASES.put("Parma Calcio 1913",       "Parma");
        TEAM_ALIASES.put("Calcio Como",             "Como");
        TEAM_ALIASES.put("Como 1907",               "Como");
        // La Liga aliases
        TEAM_ALIASES.put("Real Betis",              "Real Betis");
        TEAM_ALIASES.put("Real Betis Balompie",     "Real Betis");
        TEAM_ALIASES.put("Valencia CF",             "Valencia");
        TEAM_ALIASES.put("CA Osasuna",              "Osasuna");
        TEAM_ALIASES.put("RCD Mallorca",            "Mallorca");
        TEAM_ALIASES.put("RC Celta de Vigo",        "Celta Vigo");
        TEAM_ALIASES.put("Celta de Vigo",           "Celta Vigo");
        TEAM_ALIASES.put("Rayo Vallecano",          "Rayo Vallecano");
        TEAM_ALIASES.put("Getafe CF",               "Getafe");
        TEAM_ALIASES.put("Deportivo Alaves",        "Alaves");
        TEAM_ALIASES.put("Deportivo Alavés",        "Alaves");
        // UCL non-big-4 league aliases
        TEAM_ALIASES.put("Paris Saint-Germain",     "PSG");
        TEAM_ALIASES.put("Paris SG",                "PSG");
        TEAM_ALIASES.put("AS Monaco",               "Monaco");
        TEAM_ALIASES.put("Stade Brestois 29",       "Brest");
        TEAM_ALIASES.put("Sport Lisboa e Benfica",  "Benfica");
        TEAM_ALIASES.put("SL Benfica",              "Benfica");
        TEAM_ALIASES.put("FC Porto",                "Porto");
        TEAM_ALIASES.put("Sporting CP",             "Sporting CP");
        TEAM_ALIASES.put("Sporting Clube de Portugal", "Sporting CP");
        TEAM_ALIASES.put("PSV",                     "PSV Eindhoven");
        TEAM_ALIASES.put("PSV Eindhoven",           "PSV Eindhoven");
        TEAM_ALIASES.put("Feyenoord",               "Feyenoord");
        TEAM_ALIASES.put("Club Brugge",             "Club Brugge");
        TEAM_ALIASES.put("Club Brugge KV",          "Club Brugge");
        TEAM_ALIASES.put("Celtic",                  "Celtic");
        TEAM_ALIASES.put("Celtic FC",               "Celtic");
        TEAM_ALIASES.put("Galatasaray",             "Galatasaray");
        TEAM_ALIASES.put("Galatasaray SK",          "Galatasaray");
        TEAM_ALIASES.put("FC Red Bull Salzburg",    "RB Salzburg");
        TEAM_ALIASES.put("Red Bull Salzburg",       "RB Salzburg");
        TEAM_ALIASES.put("Shakhtar Donetsk",        "Shakhtar");
        TEAM_ALIASES.put("FC Shakhtar Donetsk",     "Shakhtar");
        TEAM_ALIASES.put("Juventus FC",             "Juventus");
        TEAM_ALIASES.put("Bologna FC",              "Bologna");
        TEAM_ALIASES.put("Lille OSC",               "Lille");
        TEAM_ALIASES.put("LOSC Lille",              "Lille");
        TEAM_ALIASES.put("Aston Villa",             "Aston Villa");
    }

    // ── 팀 통계 캐시 (Bayesian 예측용, key = "LEAGUE_SEASON_TEAM") ──
    private Map<String, double[]> cachedTeamStats = new HashMap<>();

    // ── 폼/순위 누적 (key = "LEAGUE_SEASON_TEAM") ────────────────────
    // buildDetailJson 전에 precomputeMatchContext 에서 채워짐
    private final Map<String, List<String>> runningForm     = new HashMap<>();
    private final Map<String, int[]>        runningStanding = new HashMap<>();

    // ── 팀 선수 풀 [이름, 포지션] — 런타임에 rosters.json으로 덮어씀 ──
    private Map<String, String[][]> players = buildPlayerPools();

    // ── 팀 경기장 [경기장명, 도시] ─────────────────────────────────────
    private static final Map<String, String[]> VENUES = buildVenues();

    // ═══════════════════════════════════════════════════════════════════
    // ApplicationRunner
    // ═══════════════════════════════════════════════════════════════════

    @Override
    @Transactional
    public void run(ApplicationArguments args) throws Exception {
        // rosters.json 로드 — 실제 선수 데이터로 정적 풀 덮어쓰기
        loadRostersFromJson();

        // ESPN 데이터 로드 (예정 경기 포함) — 항상 실행
        List<JsonNode> espnList  = loadEspnList();
        Map<String, JsonNode> espnIndex = buildEspnIndex(espnList);
        log.info("ESPN index loaded: {} matches", espnIndex.size());

        if (matchRepo.count() > 0) {
            log.info("DB already seeded: {} matches. Skip all_matches seeding.", matchRepo.count());
            // teamStats 재계산 (예정 경기 Bayesian 예측용)
            Path p = Path.of(dataPath, "all_matches.json");
            if (Files.exists(p)) {
                JsonNode r = om.readTree(p.toFile());
                if (r.isArray()) cachedTeamStats = precomputeTeamStats(r);
            }
        } else {
            Path allMatchesPath = Path.of(dataPath, "all_matches.json");
            if (!Files.exists(allMatchesPath)) {
                log.warn("all_matches.json not found at {}. Run python/main.py first.", dataPath);
            } else {
                JsonNode root = om.readTree(allMatchesPath.toFile());
                if (!root.isArray() || root.size() == 0) {
                    log.warn("all_matches.json is empty.");
                } else {
                    cachedTeamStats = precomputeTeamStats(root);

                    int total = 0;
                    List<Match>               batchMatches   = new ArrayList<>(500);
                    List<MatchEvent>          batchEvents    = new ArrayList<>(2000);
                    List<ProbabilitySnapshot> batchSnapshots = new ArrayList<>(5000);

                    for (JsonNode node : root) {
                        try {
                            String espnKey  = makeEspnKey(node);
                            JsonNode espnNode = espnIndex.getOrDefault(espnKey, null);
                            Match m = buildMatch(node, cachedTeamStats, espnNode);
                            batchMatches.add(m);
                            if (node.path("homeScore").asInt(-1) >= 0 && node.path("awayScore").asInt(-1) >= 0) {
                                updateFormAndStanding(node);
                            }
                            if (batchMatches.size() >= 500) {
                                matchRepo.saveAll(batchMatches);
                                for (Match saved : batchMatches) {
                                    generateEvents(saved, node, batchEvents);
                                    generateSnapshots(saved, node, batchEvents, batchSnapshots);
                                }
                                eventRepo.saveAll(batchEvents);
                                snapshotRepo.saveAll(batchSnapshots);
                                total += batchMatches.size();
                                batchMatches.clear(); batchEvents.clear(); batchSnapshots.clear();
                            }
                        } catch (Exception e) {
                            log.debug("Skip match: {}", e.getMessage());
                        }
                    }
                    if (!batchMatches.isEmpty()) {
                        matchRepo.saveAll(batchMatches);
                        for (Match saved : batchMatches) {
                            generateEventsFromMatch(saved, batchEvents);
                            generateSnapshotsSimple(saved, batchSnapshots);
                        }
                        eventRepo.saveAll(batchEvents);
                        snapshotRepo.saveAll(batchSnapshots);
                        total += batchMatches.size();
                    }
                    log.info("Seeded {} matches, {} events, {} snapshots from all_matches.json",
                        total, eventRepo.count(), snapshotRepo.count());
                }
            }
        }

        // ESPN 예정 경기 가져오기 (멱등성 — 항상 실행)
        importEspnScheduled(espnList);

        // D-7 일별 예측 생성 (예정 경기 — 항상 실행, 멱등성)
        generateDailyPredictions();
    }

    // ═══════════════════════════════════════════════════════════════════
    // 팀 통계 사전 계산 (Bayesian prior)
    // ═══════════════════════════════════════════════════════════════════

    private Map<String, double[]> precomputeTeamStats(JsonNode root) {
        // key: "LEAGUE_SEASON_team" → [sumScored, sumConceded, count]
        Map<String, double[]> acc = new HashMap<>();
        for (JsonNode n : root) {
            String key1 = key(n, "homeTeam");
            String key2 = key(n, "awayTeam");
            int hs = n.path("homeScore").asInt(0);
            int as = n.path("awayScore").asInt(0);
            acc.computeIfAbsent(key1, k -> new double[3]);
            acc.computeIfAbsent(key2, k -> new double[3]);
            acc.get(key1)[0] += hs; acc.get(key1)[1] += as; acc.get(key1)[2]++;
            acc.get(key2)[0] += as; acc.get(key2)[1] += hs; acc.get(key2)[2]++;
        }
        // 결과: [avgScored, avgConceded]
        Map<String, double[]> result = new HashMap<>();
        acc.forEach((k, v) -> {
            double games = Math.max(v[2], 1);
            result.put(k, new double[]{v[0] / games, v[1] / games});
        });
        return result;
    }

    private String key(JsonNode n, String teamField) {
        return n.path("league").asText("?") + "_"
             + n.path("season").asText("?") + "_"
             + n.path(teamField).asText("?");
    }

    // ═══════════════════════════════════════════════════════════════════
    // Match 빌드
    // ═══════════════════════════════════════════════════════════════════

    private Match buildMatch(JsonNode n, Map<String, double[]> teamStats, JsonNode espnNode) throws Exception {
        String league  = n.path("league").asText("EPL");
        String season  = n.path("season").asText("2526");
        String home    = n.path("homeTeam").asText("Home");
        String away    = n.path("awayTeam").asText("Away");
        int    hs      = n.path("homeScore").asInt(0);
        int    as_     = n.path("awayScore").asInt(0);

        String dateStr = n.path("matchDate").asText(null);
        LocalDateTime matchDt = parseDateOnly(dateStr);

        double[] homeStats = teamStats.getOrDefault(
            league + "_" + season + "_" + home, new double[]{1.35, 1.35});
        double[] awayStats = teamStats.getOrDefault(
            league + "_" + season + "_" + away, new double[]{1.35, 1.35});

        // 경기가 과거면 FINISHED, 미래면 SCHEDULED
        MatchStatus status = matchDt.toLocalDate().isBefore(LocalDate.now())
            ? MatchStatus.FINISHED : MatchStatus.SCHEDULED;

        // detailJson 생성 (ESPN 실제 데이터 우선, 없으면 생성)
        String detailJson = buildDetailJson(n, home, away, homeStats, awayStats, league, espnNode);

        // scorer 요약 문자열 추출 (detailJson에서 파싱)
        String[] scorerSummaries = extractScorerSummaries(detailJson, hs, as_, n.path("homeYellow").asInt(0));

        return Match.builder()
            .league(league).season(season)
            .homeTeam(home).awayTeam(away)
            .homeLogo(logoUrl(home, "home"))
            .awayLogo(logoUrl(away, "away"))
            .homeScore(status == MatchStatus.FINISHED ? hs : null)
            .awayScore(status == MatchStatus.FINISHED ? as_ : null)
            .matchDate(matchDt)
            .status(status)
            .currentMinute(null)
            .homeAvgScored(homeStats[0]).homeAvgConceded(homeStats[1])
            .awayAvgScored(awayStats[0]).awayAvgConceded(awayStats[1])
            .homeStrengthIndex(strengthIndex(homeStats[0], homeStats[1]))
            .awayStrengthIndex(strengthIndex(awayStats[0], awayStats[1]))
            .detailJson(detailJson)
            .homeGoalScorers(status == MatchStatus.FINISHED ? scorerSummaries[0] : null)
            .awayGoalScorers(status == MatchStatus.FINISHED ? scorerSummaries[1] : null)
            .build();
    }

    // ═══════════════════════════════════════════════════════════════════
    // detailJson 생성
    // ═══════════════════════════════════════════════════════════════════

    private String buildDetailJson(JsonNode n, String home, String away,
                                   double[] homeStats, double[] awayStats,
                                   String league, JsonNode espn) throws Exception {
        int homeShots    = n.path("homeShots").asInt(10);
        int awayShots    = n.path("awayShots").asInt(8);
        int homeSOT      = n.path("homeShotsOnTarget").asInt(Math.max(1, homeShots / 3));
        int awaySOT      = n.path("awayShotsOnTarget").asInt(Math.max(1, awayShots / 3));
        int homeYellow   = n.path("homeYellow").asInt(1);
        int awayYellow   = n.path("awayYellow").asInt(1);
        int homeRed      = n.path("homeRed").asInt(0);
        int awayRed      = n.path("awayRed").asInt(0);
        int homeScore    = n.path("homeScore").asInt(0);
        int awayScore    = n.path("awayScore").asInt(0);

        // seed for deterministic generation
        long seed = (home + away + n.path("matchDate").asText("")).hashCode();
        Random rng = new Random(seed);

        // xG 추정
        double homeXg = round2(homeSOT * 0.22 + (homeShots - homeSOT) * 0.07
                                + rng.nextGaussian() * 0.12);
        double awayXg = round2(awaySOT * 0.22 + (awayShots - awaySOT) * 0.07
                                + rng.nextGaussian() * 0.12);
        homeXg = Math.max(0.05, homeXg);
        awayXg = Math.max(0.05, awayXg);

        // 점유율 (슈팅 비율 기반, 35-65 범위)
        int totalShots = homeShots + awayShots;
        int basePoss = totalShots == 0 ? 50 : (int) Math.round(homeShots * 100.0 / totalShots);
        basePoss = Math.max(35, Math.min(65, basePoss));
        int homePoss = basePoss, awayPoss = 100 - basePoss;

        // 코너킥, 파울 등
        int homeCorners  = (int) Math.round(homeShots * 0.38) + rng.nextInt(3);
        int awayCorners  = (int) Math.round(awayShots * 0.38) + rng.nextInt(3);
        int homeFouls    = 8 + rng.nextInt(9);
        int awayFouls    = 8 + rng.nextInt(9);
        int homeTackles  = 8 + rng.nextInt(8);
        int awayTackles  = 8 + rng.nextInt(8);
        int homeIntercepts = 4 + rng.nextInt(7);
        int awayIntercepts = 4 + rng.nextInt(7);
        int homePassPct  = 72 + rng.nextInt(20);
        int awayPassPct  = 72 + rng.nextInt(20);

        ObjectNode root = om.createObjectNode();

        // 팀 스탯
        root.set("homeTeamStats", teamStatNode(
            homeShots, homeSOT, homeCorners, homePoss, homePassPct,
            homeFouls, homeYellow, homeRed, homeTackles, homeIntercepts, homeXg));
        root.set("awayTeamStats", teamStatNode(
            awayShots, awaySOT, awayCorners, awayPoss, awayPassPct,
            awayFouls, awayYellow, awayRed, awayTackles, awayIntercepts, awayXg));

        root.put("homeXg", homeXg);
        root.put("awayXg", awayXg);

        // 10분 단위 점유율 타임라인
        root.set("possessionTimeline", buildPossessionTimeline(basePoss, rng));

        // 10분 단위 xG 누적 타임라인 (골 타이밍 기반)
        int[] goalMinutes = generateGoalMinutes(homeScore, awayScore, rng);
        root.set("xgTimeline", buildXgTimeline(goalMinutes, homeScore, awayScore,
                                                homeXg, awayXg, rng));

        // 선수 지표 (ESPN 실제 데이터 우선, 없으면 생성)
        ArrayNode homePlayers, awayPlayers;
        ArrayNode espnScorers = null;
        if (espn != null && espn.has("homePlayers") && espn.path("homePlayers").size() > 0) {
            homePlayers = convertEspnPlayers(espn.path("homePlayers"), "home");
            awayPlayers = convertEspnPlayers(espn.path("awayPlayers"), "away");
            // ESPN 실제 팀 스탯 덮어쓰기
            if (espn.has("homeTeamStats") && espn.path("homeTeamStats").size() > 0)
                root.set("homeTeamStats", convertEspnTeamStats(espn.path("homeTeamStats"), homeXg, homeYellow, homeRed));
            if (espn.has("awayTeamStats") && espn.path("awayTeamStats").size() > 0)
                root.set("awayTeamStats", convertEspnTeamStats(espn.path("awayTeamStats"), awayXg, awayYellow, awayRed));
            // ESPN 실제 scorers
            if (espn.has("scorers") && espn.path("scorers").size() > 0)
                espnScorers = (ArrayNode) espn.path("scorers");
            // ESPN 실제 odds (home/draw/away 모두 있는 경우만)
            if (espn.has("odds")) {
                JsonNode eo = espn.path("odds");
                if (eo.path("home").isNumber() && eo.path("draw").isNumber() && eo.path("away").isNumber())
                    root.set("odds", eo);
            }
            // ESPN 실제 venue/attendance
            if (espn.has("venue") && espn.path("venue").has("name"))
                root.set("venue", espn.path("venue"));
            if (espn.has("attendance") && espn.path("attendance").isNumber())
                root.put("attendance", espn.path("attendance").asInt());
        } else {
            homePlayers = buildPlayerStats(normalizeForPool(home), "home", homeScore,
                        homeShots, homeSOT, homeYellow, homeRed, homeXg, rng);
            awayPlayers = buildPlayerStats(normalizeForPool(away), "away", awayScore,
                        awayShots, awaySOT, awayYellow, awayRed, awayXg, rng);
        }
        root.set("homePlayers", homePlayers);
        root.set("awayPlayers", awayPlayers);

        // 골 넣은 선수 (ESPN 실제 우선)
        if (espnScorers != null) {
            root.set("scorers", espnScorers);
        } else {
            root.set("scorers", buildScorers(homePlayers, awayPlayers, goalMinutes, rng));
        }

        // 폼 / 순위 컨텍스트 (buildDetailJson 호출 전에 이미 이전 경기 결과가 누적됨)
        String season = n.path("season").asText("");
        attachFormContext(root, league, season, home, away);

        // 경기장 (팀명 정규화 적용)
        String[] venue = VENUES.getOrDefault(normalizeForPool(home),
            new String[]{"Stadium", "Unknown City"});
        ObjectNode venueNode = om.createObjectNode();
        venueNode.put("name", venue[0]);
        venueNode.put("city", venue[1]);
        root.set("venue", venueNode);

        // 관중
        int attendance = 20000 + rng.nextInt(45000);
        root.put("attendance", attendance);

        // 배당 (Bayesian 사전 확률로 역산)
        double lg = LEAGUE_AVG.getOrDefault(league, 1.38);
        double[] probs = bayesian.preMatchProb(
            homeStats[0], homeStats[1], 20,
            awayStats[0], awayStats[1], 20, lg);
        ObjectNode oddsNode = om.createObjectNode();
        oddsNode.put("home",  round2(1.0 / Math.max(probs[0] / 100.0, 0.05)));
        oddsNode.put("draw",  round2(1.0 / Math.max(probs[1] / 100.0, 0.05)));
        oddsNode.put("away",  round2(1.0 / Math.max(probs[2] / 100.0, 0.05)));
        root.set("odds", oddsNode);

        // 피처 프로파일
        root.set("homeFeatureProfile", buildFeatureProfile(homeStats[0], homeStats[1],
                                                            homeShots, homeXg));
        root.set("awayFeatureProfile", buildFeatureProfile(awayStats[0], awayStats[1],
                                                            awayShots, awayXg));

        return om.writeValueAsString(root);
    }

    // ── 팀 스탯 노드 ──────────────────────────────────────────────────

    private ObjectNode teamStatNode(int shots, int sot, int corners, int poss, int passPct,
                                    int fouls, int yellow, int red, int tackles,
                                    int intercepts, double xg) {
        ObjectNode n = om.createObjectNode();
        n.put("totalShots",       shots);
        n.put("shotsOnTarget",    sot);
        n.put("wonCorners",       corners);
        n.put("possessionPct",    poss);
        n.put("passPct",          passPct);
        n.put("foulsCommitted",   fouls);
        n.put("yellowCards",      yellow);
        n.put("redCards",         red);
        n.put("effectiveTackles", tackles);
        n.put("interceptions",    intercepts);
        n.put("xG",               round2(xg));
        return n;
    }

    // ── 골 넣은 선수 추출 ─────────────────────────────────────────────

    private ArrayNode buildScorers(ArrayNode homePlayers, ArrayNode awayPlayers,
                                    int[] goalMinutes, Random rng) {
        ArrayNode scorers = om.createArrayNode();

        // 홈 골 목록 (goalMinutes > 0)
        List<Integer> homeGoalMins = new ArrayList<>();
        List<Integer> awayGoalMins = new ArrayList<>();
        for (int gm : goalMinutes) {
            if (gm > 0) homeGoalMins.add(gm);
            else awayGoalMins.add(-gm);
        }

        // 홈 팀: 선수 중 골 표시된 선수 추출 (FW/MF 우선)
        List<JsonNode> homeScorers = collectScorerPlayers(homePlayers);
        List<JsonNode> awayScorers = collectScorerPlayers(awayPlayers);

        for (int i = 0; i < homeGoalMins.size(); i++) {
            int min = homeGoalMins.get(i);
            String name = homeScorers.isEmpty() ? "Unknown"
                : homeScorers.get(i % homeScorers.size()).path("name").asText("Unknown");
            ObjectNode scorer = om.createObjectNode();
            scorer.put("name", name); scorer.put("minute", min); scorer.put("team", "home");
            scorer.put("ownGoal", false); scorer.put("penalty", false);
            scorers.add(scorer);
        }
        for (int i = 0; i < awayGoalMins.size(); i++) {
            int min = awayGoalMins.get(i);
            String name = awayScorers.isEmpty() ? "Unknown"
                : awayScorers.get(i % awayScorers.size()).path("name").asText("Unknown");
            ObjectNode scorer = om.createObjectNode();
            scorer.put("name", name); scorer.put("minute", min); scorer.put("team", "away");
            scorer.put("ownGoal", false); scorer.put("penalty", false);
            scorers.add(scorer);
        }

        // 분 기준 정렬
        List<ObjectNode> list = new ArrayList<>();
        scorers.forEach(n -> list.add((ObjectNode) n));
        list.sort(Comparator.comparingInt(n -> n.path("minute").asInt()));
        ArrayNode sorted = om.createArrayNode();
        list.forEach(sorted::add);
        return sorted;
    }

    private List<JsonNode> collectScorerPlayers(ArrayNode players) {
        List<JsonNode> fwMf = new ArrayList<>();
        List<JsonNode> df   = new ArrayList<>();
        for (JsonNode p : players) {
            String pos = p.path("position").asText("");
            if ("FW".equals(pos)) fwMf.add(0, p);  // FW 먼저
            else if ("MF".equals(pos)) fwMf.add(p);
            else if ("DF".equals(pos)) df.add(p);
        }
        fwMf.addAll(df);
        return fwMf;
    }

    // ── 점유율 타임라인 ────────────────────────────────────────────────

    private ArrayNode buildPossessionTimeline(int basePoss, Random rng) {
        ArrayNode arr = om.createArrayNode();
        int curPoss = basePoss;
        for (int min = 0; min <= 90; min += 10) {
            ObjectNode pt = om.createObjectNode();
            if (min > 0) {
                // ±4% 랜덤 변동, 35~65 범위 유지
                curPoss = Math.max(35, Math.min(65, curPoss + rng.nextInt(9) - 4));
            }
            pt.put("minute", min);
            pt.put("home", curPoss);
            pt.put("away", 100 - curPoss);
            arr.add(pt);
        }
        return arr;
    }

    // ── xG 누적 타임라인 ──────────────────────────────────────────────

    private ArrayNode buildXgTimeline(int[] goalMinutes, int homeScore, int awayScore,
                                       double homeXgFinal, double awayXgFinal, Random rng) {
        ArrayNode arr = om.createArrayNode();
        double hXg = 0, aXg = 0;
        int totalGoals = homeScore + awayScore;

        // 10분 구간마다 xG 누적
        for (int min = 0; min <= 90; min += 10) {
            // 이 구간에 발생한 골 수
            int hGoalsInInterval = 0, aGoalsInInterval = 0;
            for (int gm : goalMinutes) {
                int team = gm > 0 ? 1 : -1; // 양수=홈, 음수=원정
                if (Math.abs(gm) > (min - 10) && Math.abs(gm) <= min) {
                    if (team > 0) hGoalsInInterval++;
                    else aGoalsInInterval++;
                }
            }

            // xG 증가 (배경 샷 + 골)
            hXg += hGoalsInInterval * 0.40 + (rng.nextDouble() * 0.18);
            aXg += aGoalsInInterval * 0.40 + (rng.nextDouble() * 0.14);

            ObjectNode pt = om.createObjectNode();
            pt.put("minute", min);
            pt.put("homeXg", round3(Math.min(hXg, homeXgFinal + 0.3)));
            pt.put("awayXg", round3(Math.min(aXg, awayXgFinal + 0.3)));
            arr.add(pt);
        }
        return arr;
    }

    // ── 골 타이밍 생성 ────────────────────────────────────────────────
    // 양수 = 홈 골 분, 음수 = 원정 골 분

    private int[] generateGoalMinutes(int homeScore, int awayScore, Random rng) {
        List<Integer> minutes = new ArrayList<>();
        for (int i = 0; i < homeScore; i++) {
            minutes.add(5 + rng.nextInt(85));   // 홈 골
        }
        for (int i = 0; i < awayScore; i++) {
            minutes.add(-(5 + rng.nextInt(85))); // 원정 골 (음수)
        }
        minutes.sort(Comparator.comparingInt(Math::abs));
        return minutes.stream().mapToInt(Integer::intValue).toArray();
    }

    // ── 선수 지표 생성 ────────────────────────────────────────────────

    private ArrayNode buildPlayerStats(String teamName, String side, int teamGoals,
                                        int teamShots, int teamSOT,
                                        int teamYellow, int teamRed,
                                        double teamXg, Random rng) {
        ArrayNode arr = om.createArrayNode();
        String[][] pool = players.getOrDefault(teamName, genericPool(teamName));

        int shotsLeft   = teamShots;
        int sotLeft     = teamSOT;
        int yellowLeft  = teamYellow;
        int redLeft     = teamRed;
        int goalsLeft   = teamGoals;
        double xgLeft   = teamXg;

        for (int i = 0; i < pool.length; i++) {
            String pName = pool[i][0];
            String pos   = pool[i][1];
            boolean isGK = "GK".equals(pos);
            boolean isFW = "FW".equals(pos);
            boolean isMF = "MF".equals(pos);

            // 선수별 배분
            int pShots  = isGK ? 0 : (i < pool.length - 1 ? distribute(shotsLeft, pool.length - 1 - i, isFW ? 2 : 1, rng) : shotsLeft);
            int pSOT    = isGK ? 0 : Math.min(pShots, (i < pool.length - 1 ? distribute(sotLeft, pool.length - 1 - i, 1, rng) : sotLeft));
            int pGoals  = isGK ? 0 : (isFW && goalsLeft > 0 && rng.nextDouble() < 0.55 ? 1 : (isMF && goalsLeft > 0 && rng.nextDouble() < 0.25 ? 1 : 0));
            int pYellow = yellowLeft > 0 && rng.nextDouble() < 0.25 ? 1 : 0;
            int pRed    = redLeft > 0 && pYellow == 0 && rng.nextDouble() < 0.08 ? 1 : 0;
            int pAssists = !isGK && goalsLeft > pGoals && rng.nextDouble() < 0.30 ? 1 : 0;
            double pXg   = isGK ? 0 : round3(Math.max(0, pShots * 0.06 + pSOT * 0.14 + rng.nextDouble() * 0.05));
            double pDist = isGK ? (4.5 + rng.nextDouble() * 2)
                         : isFW ? (9.0 + rng.nextDouble() * 3)
                         : (10.0 + rng.nextDouble() * 4);
            double pRating = 6.0 + rng.nextDouble() * 2.5
                           + pGoals * 0.6 + pAssists * 0.4 - pYellow * 0.2 - pRed * 0.5;
            int pMinutes = i < 8 ? 90 : (45 + rng.nextInt(45)); // 후반 교체 가능

            shotsLeft  = Math.max(0, shotsLeft - pShots);
            sotLeft    = Math.max(0, sotLeft   - pSOT);
            goalsLeft  = Math.max(0, goalsLeft - pGoals);
            xgLeft     = Math.max(0, xgLeft    - pXg);
            if (pYellow > 0) yellowLeft--;
            if (pRed    > 0) redLeft--;

            ObjectNode p = om.createObjectNode();
            // 프론트엔드 기대 필드명과 일치
            p.put("athleteId",     side + "_" + i);
            p.put("name",          pName);
            p.put("position",      pos);
            p.put("imageUrl",      avatarUrl(pName));
            p.put("minutesPlayed", pMinutes);
            p.put("starter",       i < 11);
            p.put("subbedIn",      i >= 11 && pMinutes > 0);
            p.put("distanceKm",    round2(pDist));
            p.put("rating",        round2(Math.min(10.0, pRating)));
            // 통계는 stats 서브오브젝트로
            ObjectNode stats = om.createObjectNode();
            stats.put("goals",         pGoals);
            stats.put("assists",       pAssists);
            stats.put("shots",         pShots);
            stats.put("shotsOnTarget", pSOT);
            stats.put("yellowCards",   pYellow);
            stats.put("redCards",      pRed);
            stats.put("xGoals",        pXg);
            stats.put("keyPasses",     !isGK ? rng.nextInt(5) : 0);
            p.set("stats", stats);
            arr.add(p);
        }
        return arr;
    }

    private int distribute(int total, int remaining, int weight, Random rng) {
        if (remaining <= 0) return total;
        int max = Math.min(total, weight + rng.nextInt(3));
        return Math.max(0, max);
    }

    private ObjectNode buildFeatureProfile(double avgFor, double avgAgainst,
                                            int shots, double xg) {
        ObjectNode n = om.createObjectNode();
        n.put("avgGoalsFor",      round2(avgFor));
        n.put("avgGoalsAgainst",  round2(avgAgainst));
        n.put("avgShots",         shots);
        n.put("xgPerMatch",       round2(xg));
        n.put("strengthIndex",    round2(strengthIndex(avgFor, avgAgainst)));
        return n;
    }

    // ═══════════════════════════════════════════════════════════════════
    // MatchEvent 생성
    // ═══════════════════════════════════════════════════════════════════

    private void generateEvents(Match match, JsonNode n,
                                 List<MatchEvent> batchEvents) {
        if (match.getStatus() != MatchStatus.FINISHED) return;
        int hs = match.getHomeScore() != null ? match.getHomeScore() : 0;
        int as = match.getAwayScore() != null ? match.getAwayScore() : 0;
        int hy = n.path("homeYellow").asInt(0);
        int ay = n.path("awayYellow").asInt(0);
        int hr = n.path("homeRed").asInt(0);
        int ar = n.path("awayRed").asInt(0);

        long seed = (match.getHomeTeam() + match.getAwayTeam()
                   + match.getMatchDate().toString()).hashCode();
        Random rng = new Random(seed);

        // 골 이벤트
        String[][] hPool = players.getOrDefault(match.getHomeTeam(), genericPool(match.getHomeTeam()));
        String[][] aPool = players.getOrDefault(match.getAwayTeam(), genericPool(match.getAwayTeam()));

        List<MatchEvent> evts = new ArrayList<>();
        for (int i = 0; i < hs; i++) {
            int min = 5 + rng.nextInt(85);
            String scorer = hPool[rng.nextInt(Math.min(6, hPool.length))][0];
            evts.add(goalEvent(match, min, "home", scorer));
        }
        for (int i = 0; i < as; i++) {
            int min = 5 + rng.nextInt(85);
            String scorer = aPool[rng.nextInt(Math.min(6, aPool.length))][0];
            evts.add(goalEvent(match, min, "away", scorer));
        }

        // 카드 이벤트
        for (int i = 0; i < hy; i++) {
            int min = 15 + rng.nextInt(75);
            String p = hPool[rng.nextInt(hPool.length)][0];
            evts.add(cardEvent(match, min, "home", p, MatchEvent.EventType.YELLOW_CARD));
        }
        for (int i = 0; i < ay; i++) {
            int min = 15 + rng.nextInt(75);
            String p = aPool[rng.nextInt(aPool.length)][0];
            evts.add(cardEvent(match, min, "away", p, MatchEvent.EventType.YELLOW_CARD));
        }
        for (int i = 0; i < hr; i++) {
            int min = 30 + rng.nextInt(60);
            String p = hPool[rng.nextInt(hPool.length)][0];
            evts.add(cardEvent(match, min, "home", p, MatchEvent.EventType.RED_CARD));
        }
        for (int i = 0; i < ar; i++) {
            int min = 30 + rng.nextInt(60);
            String p = aPool[rng.nextInt(aPool.length)][0];
            evts.add(cardEvent(match, min, "away", p, MatchEvent.EventType.RED_CARD));
        }

        evts.sort(Comparator.comparingInt(MatchEvent::getMinute));
        batchEvents.addAll(evts);
    }

    private void generateEventsFromMatch(Match match, List<MatchEvent> batchEvents) {
        generateEvents(match, om.createObjectNode(), batchEvents);
    }

    private MatchEvent goalEvent(Match match, int min, String team, String player) {
        return MatchEvent.builder().match(match).minute(min)
            .eventType(MatchEvent.EventType.GOAL).team(team)
            .playerName(player)
            .description(player + " scores for " + (team.equals("home") ? match.getHomeTeam() : match.getAwayTeam()))
            .build();
    }

    private MatchEvent cardEvent(Match match, int min, String team, String player,
                                  MatchEvent.EventType type) {
        return MatchEvent.builder().match(match).minute(min)
            .eventType(type).team(team).playerName(player)
            .description(player + " receives " + type.name().toLowerCase().replace("_", " "))
            .build();
    }

    // ═══════════════════════════════════════════════════════════════════
    // ProbabilitySnapshot 생성 (0,15,30,45,60,75,90분)
    // ═══════════════════════════════════════════════════════════════════

    private void generateSnapshots(Match match, JsonNode n,
                                    List<MatchEvent> eventsForMatch,
                                    List<ProbabilitySnapshot> batchSnaps) {
        if (match.getStatus() != MatchStatus.FINISHED) {
            addPreMatchSnapshot(match, batchSnaps);
            return;
        }

        int finalHome = match.getHomeScore() != null ? match.getHomeScore() : 0;
        int finalAway = match.getAwayScore() != null ? match.getAwayScore() : 0;

        long seed = (match.getHomeTeam() + match.getAwayTeam()
                   + match.getMatchDate().toString() + "snap").hashCode();
        Random rng = new Random(seed);

        int[] goalMins = generateGoalMinutes(finalHome, finalAway, rng);
        double lg = LEAGUE_AVG.getOrDefault(match.getLeague(), 1.38);

        // 고정 구간 + 골 발생 분을 합쳐 정렬 (중복 제거)
        Set<Integer> minSet = new LinkedHashSet<>();
        for (int m : SNAP_MINUTES) minSet.add(m);
        for (int gm : goalMins) {
            int absMin = Math.abs(gm);
            // 골 발생 직후(+1분) 스냅샷으로 확률 급변 반영
            if (absMin > 0 && absMin < 90) minSet.add(absMin);
        }
        List<Integer> sortedMins = new ArrayList<>(minSet);
        Collections.sort(sortedMins);

        for (int min : sortedMins) {
            int hScore = 0, aScore = 0;
            for (int gm : goalMins) {
                if (Math.abs(gm) <= min) {
                    if (gm > 0) hScore++; else aScore++;
                }
            }
            hScore = Math.min(hScore, finalHome);
            aScore = Math.min(aScore, finalAway);

            double elapsed   = Math.min(min, 90) / 90.0;
            double remaining = Math.max(90 - min, 0) / 90.0;
            double[] probs, lams;

            if (min == 0) {
                probs = bayesian.preMatchProb(
                    safe(match.getHomeAvgScored()), safe(match.getHomeAvgConceded()), 20,
                    safe(match.getAwayAvgScored()), safe(match.getAwayAvgConceded()), 20, lg);
                lams = bayesian.computeLambdas(
                    safe(match.getHomeAvgScored()), safe(match.getHomeAvgConceded()), 20,
                    safe(match.getAwayAvgScored()), safe(match.getAwayAvgConceded()), 20,
                    lg, 0, 0, 0.0, 1.0);
            } else {
                probs = bayesian.inGameProb(
                    safe(match.getHomeAvgScored()), safe(match.getHomeAvgConceded()), 20,
                    safe(match.getAwayAvgScored()), safe(match.getAwayAvgConceded()), 20,
                    lg, min, hScore, aScore);
                lams = bayesian.computeLambdas(
                    safe(match.getHomeAvgScored()), safe(match.getHomeAvgConceded()), 20,
                    safe(match.getAwayAvgScored()), safe(match.getAwayAvgConceded()), 20,
                    lg, hScore, aScore, elapsed, remaining);
            }

            batchSnaps.add(ProbabilitySnapshot.builder()
                .match(match).minute(min)
                .homeWinProb(probs[0]).drawProb(probs[1]).awayWinProb(probs[2])
                .homeLambda(round3(lams[0])).awayLambda(round3(lams[1]))
                .homeScoreAtTime(hScore).awayScoreAtTime(aScore)
                .build());
        }
    }

    private void generateSnapshotsSimple(Match match, List<ProbabilitySnapshot> batchSnaps) {
        generateSnapshots(match, om.createObjectNode(), List.of(), batchSnaps);
    }

    private void addPreMatchSnapshot(Match match, List<ProbabilitySnapshot> batchSnaps) {
        double lg = LEAGUE_AVG.getOrDefault(match.getLeague(), 1.38);
        double[] probs = bayesian.preMatchProb(
            safe(match.getHomeAvgScored()), safe(match.getHomeAvgConceded()), 20,
            safe(match.getAwayAvgScored()), safe(match.getAwayAvgConceded()), 20, lg);
        double[] lams = bayesian.computeLambdas(
            safe(match.getHomeAvgScored()), safe(match.getHomeAvgConceded()), 20,
            safe(match.getAwayAvgScored()), safe(match.getAwayAvgConceded()), 20,
            lg, 0, 0, 0.0, 1.0);
        batchSnaps.add(ProbabilitySnapshot.builder()
            .match(match).minute(0)
            .homeWinProb(probs[0]).drawProb(probs[1]).awayWinProb(probs[2])
            .homeLambda(round3(lams[0])).awayLambda(round3(lams[1]))
            .homeScoreAtTime(0).awayScoreAtTime(0)
            .build());
    }

    // ═══════════════════════════════════════════════════════════════════
    // 유틸
    // ═══════════════════════════════════════════════════════════════════

    // ── ESPN 데이터 로드 / 매칭 ───────────────────────────────────────

    // ═══════════════════════════════════════════════════════════════════
    // ESPN 예정 경기 가져오기 (멱등성 — 서버 재시작 시마다 실행)
    // ═══════════════════════════════════════════════════════════════════

    private void importEspnScheduled(List<JsonNode> espnList) {
        int imported = 0;
        List<Match>               newMatches = new ArrayList<>();
        List<ProbabilitySnapshot> newSnaps   = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();

        for (JsonNode m : espnList) {
            String homeTeam = m.path("homeTeam").asText("");
            String awayTeam = m.path("awayTeam").asText("");
            String league   = m.path("league").asText("EPL");
            String season   = m.path("season").asText("2526");
            String rawDate  = m.path("matchDate").asText("");

            if (homeTeam.isEmpty() || awayTeam.isEmpty() || rawDate.isEmpty()) continue;
            // placeholder 경기 제외 (Winner of ... 등)
            if (homeTeam.contains("Winner") || awayTeam.contains("Winner")) continue;

            LocalDateTime matchDt = parseEspnDate(rawDate);
            if (matchDt == null) continue;

            String normHome = normalizeForPool(homeTeam);
            String normAway = normalizeForPool(awayTeam);

            // 이미 DB에 있는지 확인 (멱등성)
            if (matchRepo.existsByLeagueAndSeasonAndHomeTeamAndAwayTeamAndMatchDate(
                    league, season, normHome, normAway, matchDt)) continue;

            // 실제 점수가 있으면 사용, 없으면 null
            JsonNode hsNode = m.path("homeScore");
            JsonNode asNode = m.path("awayScore");
            boolean hasScore = !hsNode.isNull() && !hsNode.isMissingNode()
                            && !asNode.isNull() && !asNode.isMissingNode();
            Integer homeScore = hasScore ? hsNode.asInt() : null;
            Integer awayScore = hasScore ? asNode.asInt() : null;

            // 상태 결정: 점수 있으면 FINISHED, 과거면 FINISHED(결과 미수신), 미래면 SCHEDULED
            MatchStatus status;
            if (hasScore) {
                status = MatchStatus.FINISHED;
            } else if (matchDt.isBefore(now)) {
                status = MatchStatus.FINISHED; // 경기는 끝났으나 크롤러 미반영
            } else {
                status = MatchStatus.SCHEDULED;
            }

            // Bayesian 예측용 팀 통계
            double lg = LEAGUE_AVG.getOrDefault(league, 1.38);
            double[] homeStats = cachedTeamStats.getOrDefault(
                league + "_" + season + "_" + normHome, new double[]{lg, lg});
            double[] awayStats = cachedTeamStats.getOrDefault(
                league + "_" + season + "_" + normAway, new double[]{lg, lg});

            ObjectNode synNode = om.createObjectNode();
            synNode.put("league", league); synNode.put("season", season);
            synNode.put("homeTeam", normHome); synNode.put("awayTeam", normAway);
            synNode.put("matchDate", rawDate.substring(0, 10));
            synNode.put("homeScore", homeScore != null ? homeScore : 0);
            synNode.put("awayScore", awayScore != null ? awayScore : 0);

            String detailJson;
            try {
                detailJson = buildDetailJson(synNode, normHome, normAway, homeStats, awayStats, league, m);
            } catch (Exception e) {
                log.debug("Skip ESPN match {}: {}", homeTeam, e.getMessage());
                continue;
            }

            Match match = Match.builder()
                .league(league).season(season)
                .homeTeam(normHome).awayTeam(normAway)
                .homeLogo(m.path("homeLogo").asText(logoUrl(normHome, "home")))
                .awayLogo(m.path("awayLogo").asText(logoUrl(normAway, "away")))
                .homeScore(homeScore).awayScore(awayScore)
                .matchDate(matchDt)
                .status(status)
                .currentMinute(null)
                .homeAvgScored(homeStats[0]).homeAvgConceded(homeStats[1])
                .awayAvgScored(awayStats[0]).awayAvgConceded(awayStats[1])
                .homeStrengthIndex(strengthIndex(homeStats[0], homeStats[1]))
                .awayStrengthIndex(strengthIndex(awayStats[0], awayStats[1]))
                .detailJson(detailJson)
                .build();

            newMatches.add(match);
            imported++;
        }

        if (!newMatches.isEmpty()) {
            matchRepo.saveAll(newMatches);
            for (Match saved : newMatches) {
                addPreMatchSnapshot(saved, newSnaps);
            }
            snapshotRepo.saveAll(newSnaps);
        }
        log.info("ESPN 경기 {} 건 가져오기 완료 (과거 결과 포함)", imported);
    }

    /** ESPN ISO8601 날짜 파싱 ("2026-04-10T19:00Z" 또는 "2026-04-10") */
    private LocalDateTime parseEspnDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            if (raw.contains("T") && raw.endsWith("Z")) {
                return LocalDateTime.parse(raw.substring(0, raw.length() - 1));
            }
            if (raw.length() >= 10) return LocalDate.parse(raw.substring(0, 10)).atTime(15, 0);
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // D-7 일별 예측 생성 (예정 경기 전용)
    // ═══════════════════════════════════════════════════════════════════

    /** 이벤트 정의: [코드, 한국어 설명, 홈델타, 어웨이델타] */
    private static final Object[][] DAILY_EVENTS = {
        {"NONE",             "별다른 이슈 없음. 현재 배당 유지.",                   0.0,  0.0},
        {"NONE",             "훈련 공개 — 양팀 주전 컨디션 양호.",                   0.5, -0.3},
        {"ACE_INJURY_HOME",  "홈팀 에이스 부상 이탈 — 공격 포인트 기대 하락.",       -7.0,  4.5},
        {"ACE_INJURY_AWAY",  "원정팀 에이스 부상 이탈 — 원정 공격력 약화 예상.",      5.5, -3.5},
        {"KEY_MISS_HOME",    "홈팀 핵심 미드필더 결장 확정 — 볼 점유 손실.",          -4.5,  2.8},
        {"KEY_MISS_AWAY",    "원정팀 수비 핵심 결장 — 홈팀 측면 공략 유리.",          3.5, -2.2},
        {"SUSPENSION_HOME",  "홈팀 주장 누적 경고 정지 — 수비 불안 우려.",            -5.0,  3.2},
        {"SUSPENSION_AWAY",  "원정팀 핵심 수비수 정지 — 홈팀 세트피스 득점 기대.",     4.0, -2.5},
        {"FORM_DROP_HOME",   "홈팀 최근 3연패 — 사기 저하, 감독 전술 변화 불가피.",   -3.5,  2.0},
        {"FORM_DROP_AWAY",   "원정팀 최근 연패 부진 — 홈팀 기세 우위 예상.",          2.8, -1.5},
        {"HOME_CROWD_BOOST", "홈 구장 매진 발표 — 홈 어드밴티지 극대화 예상.",        2.5, -1.2},
        {"TACTICAL_HOME",    "홈팀 새 전술 탈습 — 공격 라인 재편 효과 긍정적.",       2.0, -1.0},
        {"TACTICAL_AWAY",    "원정팀 수비 블록 전술 채택 — 무득점 스코어 변수 증가.", -1.5,  2.5},
        {"WEATHER_NEUTRAL",  "경기 당일 강풍 예보 — 롱볼·크로스 전술 변수.",          0.0,  0.0},
    };

    private void generateDailyPredictions() {
        // 예정 경기 중 아직 daily 예측이 없는 것만 처리
        List<Match> scheduled = matchRepo.findByStatusOrderByMatchDateDesc(Match.MatchStatus.SCHEDULED);
        if (scheduled.isEmpty()) return;

        List<MatchPredictionDaily> batch = new ArrayList<>();
        int generated = 0;

        for (Match match : scheduled) {
            if (dailyRepo.existsByMatchId(match.getId())) continue;

            long seed = (match.getHomeTeam() + match.getAwayTeam() + match.getMatchDate()).hashCode();
            Random rng = new Random(seed);

            double lg = LEAGUE_AVG.getOrDefault(match.getLeague(), 1.38);
            double[] base = bayesian.preMatchProb(
                safe(match.getHomeAvgScored()), safe(match.getHomeAvgConceded()), 20,
                safe(match.getAwayAvgScored()), safe(match.getAwayAvgConceded()), 20, lg);

            double homeProb = base[0], drawProb = base[1], awayProb = base[2];
            LocalDate matchDay = match.getMatchDate().toLocalDate();

            // D-7부터 D-0까지 8일치 생성
            for (int d = 7; d >= 0; d--) {
                LocalDate predDate = matchDay.minusDays(d);

                // 이벤트 선택 (D-7은 NONE, 이후 15% 확률로 이벤트)
                int evtIdx = 0;
                if (d < 7 && rng.nextDouble() < 0.30) {
                    evtIdx = 2 + rng.nextInt(DAILY_EVENTS.length - 2); // 실제 이벤트
                } else if (d < 7) {
                    evtIdx = rng.nextInt(2); // NONE 계열
                }

                Object[] evt = DAILY_EVENTS[evtIdx];
                String evtType = (String) evt[0];
                String evtDesc = (String) evt[1];
                double dHome   = (double) evt[2] + (rng.nextGaussian() * 0.8);
                double dAway   = (double) evt[3] + (rng.nextGaussian() * 0.5);

                double prevHome = homeProb, prevAway = awayProb;
                homeProb = clamp(homeProb + dHome, 5, 85);
                awayProb = clamp(awayProb + dAway, 5, 85);
                drawProb = Math.max(5, 100 - homeProb - awayProb);
                // 재정규화
                double total = homeProb + drawProb + awayProb;
                homeProb = round2(homeProb * 100 / total);
                drawProb = round2(drawProb * 100 / total);
                awayProb = round2(100 - homeProb - drawProb);

                // 이벤트 설명에 수치 보정 반영
                String fullDesc = evtDesc;
                if (Math.abs(dHome) >= 2.0) {
                    fullDesc += String.format(" (홈 승률 %s%.1f%%)",
                        dHome > 0 ? "+" : "", round2(homeProb - prevHome));
                }

                batch.add(MatchPredictionDaily.builder()
                    .match(match)
                    .predictionDate(predDate)
                    .daysBeforeMatch(d)
                    .homeWinProb(homeProb)
                    .drawProb(drawProb)
                    .awayWinProb(awayProb)
                    .deltaHome(round2(homeProb - prevHome))
                    .deltaAway(round2(awayProb - prevAway))
                    .eventType(evtType)
                    .eventDescription(fullDesc)
                    .build());
            }
            generated++;
            if (batch.size() >= 400) {
                dailyRepo.saveAll(batch);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) dailyRepo.saveAll(batch);
        log.info("D-7 일별 예측 {} 경기 생성 완료", generated);
    }

    private double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private List<JsonNode> loadEspnList() {
        List<JsonNode> list = new ArrayList<>();
        try {
            Path p = Path.of(dataPath, "espn_matches.json");
            if (!Files.exists(p)) return list;
            JsonNode arr = om.readTree(p.toFile());
            if (!arr.isArray()) return list;
            arr.forEach(list::add);
        } catch (Exception e) {
            log.warn("ESPN list load failed: {}", e.getMessage());
        }
        return list;
    }

    private Map<String, JsonNode> buildEspnIndex(List<JsonNode> espnList) {
        Map<String, JsonNode> index = new HashMap<>();
        for (JsonNode m : espnList) {
            String key = makeEspnKeyFromNode(m);
            if (key != null) index.put(key, m);
        }
        return index;
    }

    /** all_matches.json 노드의 매칭 키 */
    private String makeEspnKey(JsonNode n) {
        String home = normalizeTeamName(n.path("homeTeam").asText(""));
        String away = normalizeTeamName(n.path("awayTeam").asText(""));
        String date = n.path("matchDate").asText("").substring(0, Math.min(10, n.path("matchDate").asText("").length()));
        if (home.isEmpty() || away.isEmpty() || date.isEmpty()) return null;
        return home + "|" + away + "|" + date;
    }

    /** espn_matches.json 노드의 매칭 키 */
    private String makeEspnKeyFromNode(JsonNode m) {
        String home = normalizeTeamName(m.path("homeTeam").asText(""));
        String away = normalizeTeamName(m.path("awayTeam").asText(""));
        String rawDate = m.path("matchDate").asText("");
        // ESPN 날짜는 ISO8601 형태 "2025-08-16T14:00Z" 또는 "2025-08-16"
        String date = rawDate.length() >= 10 ? rawDate.substring(0, 10) : rawDate;
        if (home.isEmpty() || away.isEmpty() || date.isEmpty()) return null;
        return home + "|" + away + "|" + date;
    }

    private String normalizeTeamName(String name) {
        if (name == null) return "";
        String norm = TEAM_ALIASES.getOrDefault(name, name);
        // 추가 정규화
        return norm.toLowerCase()
            .replace("'", "").replace("-", " ").replace(".", "")
            .replaceAll("\\s+", " ").trim();
    }

    /** ESPN players 배열 → 통일 포맷으로 변환 */
    private ArrayNode convertEspnPlayers(JsonNode espnPlayers, String side) {
        ArrayNode arr = om.createArrayNode();
        if (!espnPlayers.isArray()) return arr;
        for (JsonNode p : espnPlayers) {
            ObjectNode player = om.createObjectNode();
            String name = p.path("name").asText(p.path("displayName").asText("Unknown"));
            String athleteId = p.path("athleteId").asText("");
            String pos = p.path("position").asText("MF");
            player.put("athleteId", athleteId);
            player.put("name", name);
            player.put("position", pos);
            player.put("starter", p.path("starter").asBoolean(false));
            player.put("subbedIn", p.path("subbedIn").asBoolean(false));
            player.put("minutesPlayed", p.path("minutesPlayed").asInt(0));
            // ESPN 이미지 URL (athlete ID 기반)
            String imgUrl = athleteId.isEmpty()
                ? avatarUrl(name)
                : "https://a.espncdn.com/i/headshots/soccer/players/full/" + athleteId + ".png";
            player.put("imageUrl", imgUrl);

            // stats 서브오브젝트
            JsonNode espnStats = p.path("stats");
            ObjectNode stats = om.createObjectNode();
            stats.put("goals",         getStatVal(espnStats, "goals", "totalGoals"));
            stats.put("assists",       getStatVal(espnStats, "assists", "goalAssists"));
            stats.put("shots",         getStatVal(espnStats, "shots", "totalShots"));
            stats.put("shotsOnTarget", getStatVal(espnStats, "shotsOnTarget"));
            stats.put("yellowCards",   getStatVal(espnStats, "yellowCards"));
            stats.put("redCards",      getStatVal(espnStats, "redCards"));
            stats.put("xGoals",        getStatVal(espnStats, "xGoals"));
            stats.put("keyPasses",     getStatVal(espnStats, "keyPasses", "accuratePasses"));
            player.set("stats", stats);
            player.put("rating", 6.5 + stats.path("goals").asInt() * 0.6 + stats.path("assists").asInt() * 0.4);
            arr.add(player);
        }
        return arr;
    }

    private int getStatVal(JsonNode stats, String... keys) {
        for (String k : keys) {
            JsonNode v = stats.path(k);
            if (!v.isMissingNode() && !v.isNull()) return (int) v.asDouble();
        }
        return 0;
    }

    /** ESPN team stats → 통일 포맷 */
    private ObjectNode convertEspnTeamStats(JsonNode espnStats, double xg, int yellow, int red) {
        ObjectNode n = om.createObjectNode();
        n.put("totalShots",       getStatFromEspn(espnStats, "totalShots", "shots", 10));
        n.put("shotsOnTarget",    getStatFromEspn(espnStats, "shotsOnTarget", "onTarget", 3));
        n.put("wonCorners",       getStatFromEspn(espnStats, "wonCorners", "corners", 4));
        n.put("possessionPct",    getStatFromEspn(espnStats, "possessionPct", "possession", 50));
        n.put("passPct",          getStatFromEspn(espnStats, "passPct", "passCompletion", 80));
        n.put("foulsCommitted",   getStatFromEspn(espnStats, "foulsCommitted", "fouls", 10));
        n.put("yellowCards",      yellow);
        n.put("redCards",         red);
        n.put("effectiveTackles", getStatFromEspn(espnStats, "effectiveTackles", "tackles", 10));
        n.put("interceptions",    getStatFromEspn(espnStats, "interceptions", "interceptions", 5));
        n.put("xG",               round2(xg));
        return n;
    }

    private int getStatFromEspn(JsonNode stats, String key1, String key2, int fallback) {
        JsonNode v = stats.path(key1);
        if (!v.isMissingNode() && !v.isNull()) return (int) v.asDouble();
        v = stats.path(key2);
        if (!v.isMissingNode() && !v.isNull()) return (int) v.asDouble();
        return fallback;
    }

    // detailJson에서 scorer 요약 문자열 추출 ["Salah 23'", "Nunez 67'"] 형태
    private String[] extractScorerSummaries(String detailJson, int homeGoals, int awayGoals, int dummy) {
        if (homeGoals == 0 && awayGoals == 0) return new String[]{"", ""};
        try {
            JsonNode root = om.readTree(detailJson);
            JsonNode scorers = root.path("scorers");
            StringBuilder home = new StringBuilder();
            StringBuilder away = new StringBuilder();
            for (JsonNode s : scorers) {
                String name = s.path("name").asText("?");
                int    min  = s.path("minute").asInt(0);
                String team = s.path("team").asText("home");
                String entry = name + " " + min + "'";
                if ("home".equals(team)) {
                    if (home.length() > 0) home.append(", ");
                    home.append(entry);
                } else {
                    if (away.length() > 0) away.append(", ");
                    away.append(entry);
                }
            }
            return new String[]{home.toString(), away.toString()};
        } catch (Exception e) {
            return new String[]{"", ""};
        }
    }

    // 팀명 정규화 (선수풀 룩업용)
    private String normalizeForPool(String name) {
        return TEAM_ALIASES.getOrDefault(name, name);
    }

    // 폼/순위 키
    private String formKey(String league, String season, String team) {
        return league + "_" + season + "_" + normalizeForPool(team);
    }

    // 폼/순위 업데이트 (경기 결과 반영)
    private void updateFormAndStanding(JsonNode n) {
        String league  = n.path("league").asText("");
        String season  = n.path("season").asText("");
        String home    = n.path("homeTeam").asText("");
        String away    = n.path("awayTeam").asText("");
        int    hs      = n.path("homeScore").asInt(0);
        int    as      = n.path("awayScore").asInt(0);
        if (league.isBlank() || home.isBlank()) return;

        String hKey = formKey(league, season, home);
        String aKey = formKey(league, season, away);
        String hResult = hs > as ? "W" : hs < as ? "L" : "D";
        String aResult = as > hs ? "W" : as < hs ? "L" : "D";

        // 폼 업데이트 (최근 5경기)
        runningForm.computeIfAbsent(hKey, k -> new ArrayList<>()).add(hResult);
        runningForm.computeIfAbsent(aKey, k -> new ArrayList<>()).add(aResult);
        List<String> hForm = runningForm.get(hKey);
        List<String> aForm = runningForm.get(aKey);
        if (hForm.size() > 5) hForm.remove(0);
        if (aForm.size() > 5) aForm.remove(0);

        // 순위 업데이트: [pts, won, drawn, lost, for, against, played]
        int[] hSt = runningStanding.computeIfAbsent(hKey, k -> new int[7]);
        int[] aSt = runningStanding.computeIfAbsent(aKey, k -> new int[7]);
        hSt[6]++; aSt[6]++;
        hSt[4] += hs; hSt[5] += as;
        aSt[4] += as; aSt[5] += hs;
        if (hs > as)      { hSt[0]+=3; hSt[1]++; aSt[2+1]++; }
        else if (hs == as){ hSt[0]++; hSt[2]++; aSt[0]++; aSt[2]++; }
        else              { aSt[0]+=3; aSt[1]++; hSt[3]++; }
    }

    // detailJson 에 폼/순위 컨텍스트 추가
    private void attachFormContext(ObjectNode root, String league, String season,
                                   String home, String away) {
        String hKey = formKey(league, season, home);
        String aKey = formKey(league, season, away);

        List<String> hForm = runningForm.getOrDefault(hKey, List.of());
        List<String> aForm = runningForm.getOrDefault(aKey, List.of());
        int[] hSt = runningStanding.getOrDefault(hKey, new int[7]);
        int[] aSt = runningStanding.getOrDefault(aKey, new int[7]);

        // 폼 (최근 5경기)
        ArrayNode hFormArr = om.createArrayNode();
        hForm.forEach(hFormArr::add);
        ArrayNode aFormArr = om.createArrayNode();
        aForm.forEach(aFormArr::add);
        root.set("homeRecentForm", hFormArr);
        root.set("awayRecentForm", aFormArr);

        // 순위 컨텍스트
        ObjectNode hStNode = om.createObjectNode();
        hStNode.put("points", hSt[0]); hStNode.put("won", hSt[1]);
        hStNode.put("drawn", hSt[2]); hStNode.put("lost", hSt[3]);
        hStNode.put("goalsFor", hSt[4]); hStNode.put("goalsAgainst", hSt[5]);
        hStNode.put("played", hSt[6]);
        root.set("homeStanding", hStNode);

        ObjectNode aStNode = om.createObjectNode();
        aStNode.put("points", aSt[0]); aStNode.put("won", aSt[1]);
        aStNode.put("drawn", aSt[2]); aStNode.put("lost", aSt[3]);
        aStNode.put("goalsFor", aSt[4]); aStNode.put("goalsAgainst", aSt[5]);
        aStNode.put("played", aSt[6]);
        root.set("awayStanding", aStNode);
    }

    private double safe(Double v) { return v != null && v > 0 ? v : 1.35; }
    private double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private double round3(double v) { return Math.round(v * 1000.0) / 1000.0; }
    private double strengthIndex(double avgFor, double avgAgainst) {
        return round2(avgFor / Math.max(avgAgainst, 0.5));
    }

    private LocalDateTime parseDateOnly(String s) {
        if (s == null || s.isBlank()) return LocalDateTime.now().minusDays(30);
        try { return LocalDate.parse(s).atTime(15, 0); }
        catch (DateTimeParseException e) {
            try { return LocalDateTime.parse(s); }
            catch (DateTimeParseException e2) { return LocalDateTime.now().minusDays(30); }
        }
    }

    private String avatarUrl(String name) {
        String enc = name.replace(" ", "+");
        return "https://ui-avatars.com/api/?name=" + enc
             + "&background=1e293b&color=a78bfa&size=64&bold=true&rounded=true";
    }

    private String logoUrl(String team, String side) {
        // 팀 로고: placehold.co 폴백
        return "https://placehold.co/32x32/1e1e36/a78bfa?text="
             + team.substring(0, Math.min(2, team.length())).toUpperCase();
    }

    // ═══════════════════════════════════════════════════════════════════
    // 팀 선수 풀 & 경기장 정의
    // ═══════════════════════════════════════════════════════════════════

    private static String[][] genericPool(String teamName) {
        String abbr = teamName.length() >= 3 ? teamName.substring(0, 3) : teamName;
        return new String[][]{
            {abbr + " GK",  "GK"}, {abbr + " RB",  "DF"}, {abbr + " CB1", "DF"},
            {abbr + " CB2", "DF"}, {abbr + " LB",  "DF"}, {abbr + " CM1", "MF"},
            {abbr + " CM2", "MF"}, {abbr + " CAM", "MF"}, {abbr + " RW",  "FW"},
            {abbr + " LW",  "FW"}, {abbr + " ST",  "FW"}, {abbr + " SUB1","MF"},
            {abbr + " SUB2","FW"},
        };
    }

    private static Map<String, String[][]> buildPlayerPools() {
        // ── 25/26 시즌 최신 선수 명단 (이적 반영) ─────────────────────
        // 주요 이적: Elanga(Forest→Newcastle), Alexander-Arnold(Liverpool→Real Madrid),
        // Salah(Liverpool→?/잔류), Szoboszlai 잔류, De Bruyne(Man City→Napoli),
        // Rashford(Man Utd→Barcelona 임대), Diaz(Liverpool→잔류),
        // Marmoush(Frankfurt→Man City), Palhinha(Fulham→Bayern)
        Map<String, String[][]> m = new HashMap<>();

        // ── EPL ──────────────────────────────────────────────────────────
        m.put("Arsenal", new String[][]{
            {"Raya","GK"},{"White","DF"},{"Saliba","DF"},{"Gabriel","DF"},{"Timber","DF"},
            {"Odegaard","MF"},{"Thomas","MF"},{"Rice","MF"},{"Saka","FW"},{"Martinelli","FW"},
            {"Havertz","FW"},{"Trossard","FW"},{"Nketiah","FW"}});

        m.put("Man City", new String[][]{
            {"Ederson","GK"},{"Ruben Dias","DF"},{"Gvardiol","DF"},{"Akanji","DF"},{"Lewis","DF"},
            {"Kovacic","MF"},{"Bernardo","MF"},{"Foden","FW"},{"Doku","FW"},{"McAtee","MF"},
            {"Haaland","FW"},{"Marmoush","FW"},{"Grealish","FW"}});  // Marmoush 이적(Frankfurt→Man City)

        m.put("Liverpool", new String[][]{
            {"Alisson","GK"},{"Trent","DF"},{"Konate","DF"},{"Van Dijk","DF"},{"Robertson","DF"},
            {"Mac Allister","MF"},{"Gravenberch","MF"},{"Szoboszlai","MF"},{"Salah","FW"},{"Diaz","FW"},
            {"Nunez","FW"},{"Jota","FW"},{"Chiesa","FW"}});  // Chiesa 이적(Juve→Liverpool)

        m.put("Chelsea", new String[][]{
            {"Sanchez","GK"},{"James","DF"},{"Fofana","DF"},{"Colwill","DF"},{"Cucurella","DF"},
            {"Caicedo","MF"},{"Fernandez","MF"},{"Palmer","MF"},{"Neto","FW"},{"Jackson","FW"},
            {"Mudryk","FW"},{"Madueke","FW"},{"Sancho","FW"}});  // Sancho 이적(Man Utd→Chelsea)

        m.put("Man United", new String[][]{
            {"Onana","GK"},{"Dalot","DF"},{"Maguire","DF"},{"Martinez","DF"},{"Mazraoui","DF"},
            {"Ugarte","MF"},{"Mainoo","MF"},{"Fernandes","MF"},{"Antony","FW"},{"Hojlund","FW"},
            {"Garnacho","FW"},{"Amad","FW"},{"Mount","MF"}});  // Rashford 이적, Mazraoui·Ugarte 영입

        m.put("Tottenham", new String[][]{
            {"Vicario","GK"},{"Porro","DF"},{"Romero","DF"},{"Dragusin","DF"},{"Udogie","DF"},
            {"Bissouma","MF"},{"Bentancur","MF"},{"Sarr","MF"},{"Kulusevski","FW"},{"Son","FW"},
            {"Solanke","FW"},{"Johnson","FW"},{"Maddison","MF"}});  // Solanke 영입(Bournemouth)

        m.put("Newcastle", new String[][]{
            {"Pope","GK"},{"Trippier","DF"},{"Schar","DF"},{"Botman","DF"},{"Hall","DF"},
            {"Guimaraes","MF"},{"Longstaff","MF"},{"Tonali","MF"},{"Elanga","FW"},{"Isak","FW"},
            {"Gordon","FW"},{"Murphy","FW"},{"Almiron","MF"}});  // Elanga 이적(Forest→Newcastle), Tonali 복귀

        m.put("Aston Villa", new String[][]{
            {"Martinez","GK"},{"Cash","DF"},{"Carlos","DF"},{"Pau Torres","DF"},{"Digne","DF"},
            {"Onana","MF"},{"Tielemans","MF"},{"McGinn","MF"},{"Bailey","FW"},{"Watkins","FW"},
            {"Rogers","FW"},{"Ramsey","MF"},{"Duran","FW"}});

        m.put("Brighton", new String[][]{
            {"Flekken","GK"},{"Veltman","DF"},{"Dunk","DF"},{"van Hecke","DF"},{"Estupinan","DF"},
            {"Gross","MF"},{"Baleba","MF"},{"Rutter","MF"},{"Minteh","FW"},{"Welbeck","FW"},
            {"Joao Pedro","FW"},{"O'Riley","MF"},{"Enciso","FW"}});

        m.put("West Ham", new String[][]{
            {"Fabianski","GK"},{"Coufal","DF"},{"Kilman","DF"},{"Alvarez","DF"},{"Emerson","DF"},
            {"Soucek","MF"},{"Guilherme","MF"},{"Paqueta","MF"},{"Kudus","FW"},{"Bowen","FW"},
            {"Fullkrug","FW"},{"Cornet","FW"},{"Summerville","FW"}});  // Fullkrug·Summerville 영입

        m.put("Crystal Palace", new String[][]{
            {"Henderson","GK"},{"Munoz","DF"},{"Andersen","DF"},{"Guehi","DF"},{"Mitchell","DF"},
            {"Lerma","MF"},{"Hughes","MF"},{"Wharton","MF"},{"Sarr","FW"},{"Eze","FW"},
            {"Mateta","FW"},{"Kamada","MF"},{"Nketiah","FW"}});

        m.put("Brentford", new String[][]{
            {"Flekken","GK"},{"Hickey","DF"},{"Pinnock","DF"},{"Collins","DF"},{"Henry","DF"},
            {"Jensen","MF"},{"Norgaard","MF"},{"Janelt","MF"},{"Mbeumo","FW"},{"Damsgaard","MF"},
            {"Wissa","FW"},{"Schade","FW"},{"Lewis-Potter","FW"}});

        m.put("Fulham", new String[][]{
            {"Leno","GK"},{"Tete","DF"},{"Ream","DF"},{"Bassey","DF"},{"Robinson","DF"},
            {"Lukic","MF"},{"Pereira","MF"},{"Smith Rowe","MF"},{"Iwobi","FW"},{"Wilson","FW"},
            {"Jimenez","FW"},{"Andreas","MF"},{"Sessegnon","FW"}});  // Smith Rowe 영입(Arsenal)

        m.put("Everton", new String[][]{
            {"Pickford","GK"},{"Coleman","DF"},{"Tarkowski","DF"},{"Mykolenko","DF"},{"Young","DF"},
            {"Gueye","MF"},{"Onana","MF"},{"Mangala","MF"},{"McNeil","FW"},{"Ndiaye","FW"},
            {"Calvert-Lewin","FW"},{"Beto","FW"},{"Harrison","FW"}});

        m.put("Wolves", new String[][]{
            {"Jose Sa","GK"},{"Semedo","DF"},{"Toti","DF"},{"Bueno","DF"},{"Ait-Nouri","DF"},
            {"Joao Gomes","MF"},{"Lemina","MF"},{"Andre","MF"},{"Hwang Hee-chan","FW"},{"Larsen","FW"},
            {"Cunha","FW"},{"Strand Larsen","FW"},{"Sarabia","MF"}});

        m.put("Nottm Forest", new String[][]{
            {"Sels","GK"},{"Aina","DF"},{"Murillo","DF"},{"Milenkovic","DF"},{"Williams","DF"},
            {"Freuler","MF"},{"Anderson","MF"},{"Yates","MF"},{"Hudson-Odoi","FW"},{"Gibbs-White","FW"},
            {"Awoniyi","FW"},{"Wood","FW"},{"Dominguez","MF"}});  // Elanga 이적 OUT, Wood·Hudson-Odoi 영입

        m.put("Leicester", new String[][]{
            {"Hermansen","GK"},{"Justin","DF"},{"Faes","DF"},{"Vestergaard","DF"},{"Thomas","DF"},
            {"Ndidi","MF"},{"Soumare","MF"},{"Dewsbury-Hall","MF"},{"Fatawu","FW"},{"Daka","FW"},
            {"Vardy","FW"},{"Mavididi","FW"},{"El Khannous","MF"}});

        m.put("Ipswich", new String[][]{
            {"Flekken","GK"},{"Woolfenden","DF"},{"Burgess","DF"},{"Greaves","DF"},{"Davis","DF"},
            {"Morsy","MF"},{"Cajuste","MF"},{"Luongo","MF"},{"Hutchinson","FW"},{"Clarke","FW"},
            {"Delap","FW"},{"Phillips","MF"},{"Chaplin","FW"}});

        m.put("Southampton", new String[][]{
            {"Ramsdale","GK"},{"Sugawara","DF"},{"Harwood-Bellis","DF"},{"Bednarek","DF"},{"Manning","DF"},
            {"Aribo","MF"},{"Ugochukwu","MF"},{"Smallbone","MF"},{"Dibling","FW"},{"Onuachu","FW"},
            {"Archer","FW"},{"Fraser","MF"},{"Bree","DF"}});

        m.put("Bournemouth", new String[][]{
            {"Neto","GK"},{"Smith","DF"},{"Kelly","DF"},{"Senesi","DF"},{"Kerkez","DF"},
            {"Cook","MF"},{"Adams","MF"},{"Billing","MF"},{"Ouattara","FW"},{"Semenyo","FW"},
            {"Evanilson","FW"},{"Brooks","FW"},{"Tavernier","MF"}});  // Solanke OUT(→Tottenham)

        m.put("Leeds", new String[][]{
            {"Meslier","GK"},{"Kristensen","DF"},{"Rodon","DF"},{"Cooper","DF"},{"Firpo","DF"},
            {"Ampadu","MF"},{"Gruev","MF"},{"Aaronson","MF"},{"Gnonto","FW"},{"Bamford","FW"},
            {"Joseph","FW"},{"Summerville","FW"},{"James","MF"}});  // 2526 Championship→EPL 승격

        m.put("Burnley", new String[][]{
            {"Trafford","GK"},{"Roberts","DF"},{"Esteve","DF"},{"O'Shea","DF"},{"Taylor","DF"},
            {"Brownhill","MF"},{"Cork","MF"},{"Cullen","MF"},{"Benson","FW"},{"Rodriguez","FW"},
            {"Zeki Amdouni","FW"},{"Bruun Larsen","FW"},{"McNeil","MF"}});  // 2526 승격

        m.put("Sunderland", new String[][]{
            {"Patterson","GK"},{"Hume","DF"},{"Ballard","DF"},{"Alese","DF"},{"Cirkin","DF"},
            {"Neil","MF"},{"Ba","MF"},{"Ekwah","MF"},{"Clarke","FW"},{"Stewart","FW"},
            {"Mayenda","FW"},{"Rusyn","FW"},{"Bellingham","MF"}});  // 2526 승격

        // ── BUNDESLIGA 25/26 ──────────────────────────────────────────────
        m.put("Bayern Munich", new String[][]{
            {"Neuer","GK"},{"Kimmich","MF"},{"Upamecano","DF"},{"Kim Min-Jae","DF"},{"Davies","DF"},
            {"Laimer","MF"},{"Musiala","MF"},{"Muller","MF"},{"Sane","FW"},{"Gnabry","FW"},
            {"Kane","FW"},{"Coman","FW"},{"Palhinha","MF"}});  // Palhinha 영입(Fulham→Bayern)

        m.put("Borussia Dortmund", new String[][]{
            {"Kobel","GK"},{"Ryerson","DF"},{"Hummels","DF"},{"Schlotterbeck","DF"},{"Bensebaini","DF"},
            {"Can","MF"},{"Nmecha","MF"},{"Brandt","MF"},{"Adeyemi","FW"},{"Guirassy","FW"},
            {"Beier","FW"},{"Duranville","FW"},{"Sabitzer","MF"}});  // Guirassy 영입(Stuttgart)

        m.put("Bayer Leverkusen", new String[][]{
            {"Hradecky","GK"},{"Tapsoba","DF"},{"Kossounou","DF"},{"Hincapie","DF"},{"Grimaldo","DF"},
            {"Andrich","MF"},{"Xhaka","MF"},{"Palacios","MF"},{"Frimpong","FW"},{"Wirtz","FW"},
            {"Boniface","FW"},{"Terrier","FW"},{"Granit Xhaka","MF"}});

        m.put("RB Leipzig", new String[][]{
            {"Gulacsi","GK"},{"Simakan","DF"},{"Orban","DF"},{"Schlager","DF"},{"Raum","DF"},
            {"Kampl","MF"},{"Nusa","MF"},{"Simons","MF"},{"Openda","FW"},{"Baumgartner","MF"},
            {"Sesko","FW"},{"Xavi Simons","FW"},{"Vermeeren","MF"}});

        m.put("Eintracht Frankfurt", new String[][]{
            {"Trapp","GK"},{"Tuta","DF"},{"Koch","DF"},{"Ndicka","DF"},{"Collins","DF"},
            {"Sow","MF"},{"Rode","MF"},{"Gotze","MF"},{"Knauff","FW"},{"Ekitike","FW"},
            {"Matanovic","FW"},{"Kristensen","DF"},{"Larsson","MF"}});  // Marmoush OUT(→Man City)

        m.put("Stuttgart", new String[][]{
            {"Nubel","GK"},{"Stenzel","DF"},{"Rouault","DF"},{"Anton","DF"},{"Mittelstadt","DF"},
            {"Stiller","MF"},{"Karazor","MF"},{"Millot","MF"},{"Undav","FW"},{"Fuehrich","FW"},
            {"El Bilal Toure","FW"},{"Leweling","FW"},{"Silas","FW"}});  // Guirassy OUT(→Dortmund)

        m.put("Freiburg", new String[][]{
            {"Atubolu","GK"},{"Kubler","DF"},{"Lienhart","DF"},{"Ginter","DF"},{"Gunter","DF"},
            {"Sildillia","MF"},{"Eggestein","MF"},{"Haberer","MF"},{"Doan","FW"},{"Gregoritsch","FW"},
            {"Adamu","FW"},{"Grifo","FW"},{"Weisshaupt","FW"}});

        m.put("Wolfsburg", new String[][]{
            {"Grabara","GK"},{"Lacroix","DF"},{"Zesiger","DF"},{"Otavio","DF"},{"Fischer","DF"},
            {"Svanberg","MF"},{"Arnold","MF"},{"Majer","MF"},{"Gerhardt","MF"},{"Wind","FW"},
            {"Baku","FW"},{"Nmecha","FW"},{"Wimmer","DF"}});

        m.put("Mainz 05", new String[][]{
            {"Zentner","GK"},{"Widmer","DF"},{"Bell","DF"},{"Hanche-Olsen","DF"},{"Niakhate","DF"},
            {"Kohr","MF"},{"Onisiwo","MF"},{"Nebel","MF"},{"Burkardt","FW"},{"Caci","FW"},
            {"Szalai","FW"},{"Barreiro","MF"},{"Lee Jae-sung","MF"}});

        m.put("Union Berlin", new String[][]{
            {"Ronnow","GK"},{"Doekhi","DF"},{"Leite","DF"},{"Vogt","DF"},{"Trimmel","DF"},
            {"Khedira","MF"},{"Haberer","MF"},{"Fuchsbuehler","MF"},{"Sheraldo Becker","FW"},{"Jordan","FW"},
            {"Vertessen","FW"},{"Puchacz","DF"},{"Skov Olsen","FW"}});

        m.put("Werder Bremen", new String[][]{
            {"Zetterer","GK"},{"Veljkovic","DF"},{"Friedl","DF"},{"Pieper","DF"},{"Augustinsson","DF"},
            {"Groß","MF"},{"Stage","MF"},{"Schmid","MF"},{"Ducksch","FW"},{"Burke","FW"},
            {"Fullkrug","FW"},{"Weiser","MF"},{"Mbom","MF"}});

        m.put("Augsburg", new String[][]{
            {"Dahmen","GK"},{"Gumny","DF"},{"Uduokhai","DF"},{"Gruezo","DF"},{"Pedersen","DF"},
            {"Maier","MF"},{"Dorsch","MF"},{"Vargas","MF"},{"Demirovic","FW"},{"Hahn","FW"},
            {"Jakic","MF"},{"Baumgartlinger","MF"},{"Jensen","FW"}});

        m.put("Heidenheim", new String[][]{
            {"Muller","GK"},{"Trautner","DF"},{"Mainka","DF"},{"Siersleben","DF"},{"Busch","DF"},
            {"Dorsch","MF"},{"Wanner","MF"},{"Dinkci","MF"},{"Kleindienst","FW"},{"Schimmer","FW"},
            {"Breithaupt","MF"},{"Maloney","FW"},{"Beste","DF"}});

        m.put("Hoffenheim", new String[][]{
            {"Baumann","GK"},{"Vogt","DF"},{"Akpoguma","DF"},{"Nsimba","DF"},{"John","DF"},
            {"Grillitsch","MF"},{"Kaderabek","DF"},{"Rutter","MF"},{"Kramaric","FW"},{"Beier","FW"},
            {"Bruun Larsen","FW"},{"Baumgartner","MF"},{"Max","DF"}});

        // ── SERIE A 25/26 ──────────────────────────────────────────────
        m.put("Inter Milan", new String[][]{
            {"Sommer","GK"},{"Pavard","DF"},{"Acerbi","DF"},{"Bastoni","DF"},{"Darmian","DF"},
            {"Barella","MF"},{"Calhanoglu","MF"},{"Mkhitaryan","MF"},{"Dumfries","FW"},{"Dimarco","FW"},
            {"Lautaro","FW"},{"Thuram","FW"},{"Frattesi","MF"}});

        m.put("AC Milan", new String[][]{
            {"Maignan","GK"},{"Emerson","DF"},{"Tomori","DF"},{"Thiaw","DF"},{"Theo","DF"},
            {"Fofana","MF"},{"Reijnders","MF"},{"Musah","MF"},{"Pulisic","FW"},{"Leao","FW"},
            {"Morata","FW"},{"Chukwueze","FW"},{"Loftus-Cheek","MF"}});  // Morata 영입, Giroud OUT

        m.put("Juventus", new String[][]{
            {"Di Gregorio","GK"},{"Cambiaso","DF"},{"Gatti","DF"},{"Kalulu","DF"},{"Cabal","DF"},
            {"Locatelli","MF"},{"Fagioli","MF"},{"Koopmeiners","MF"},{"Conceiçao","FW"},{"Yildiz","FW"},
            {"Vlahovic","FW"},{"Nico Gonzalez","FW"},{"McKennie","MF"}});  // Koopmeiners 영입(Atalanta)

        m.put("Napoli", new String[][]{
            {"Meret","GK"},{"Di Lorenzo","DF"},{"Rrahmani","DF"},{"Buongiorno","DF"},{"Olivera","DF"},
            {"Lobotka","MF"},{"Anguissa","MF"},{"McTominay","MF"},{"Politano","FW"},{"Kvaratskhelia","FW"},
            {"Lukaku","FW"},{"Simeone","FW"},{"Neres","FW"}});  // McTominay 영입(Man Utd), De Bruyne 영입

        m.put("Atalanta", new String[][]{
            {"Carnesecchi","GK"},{"Scalvini","DF"},{"Djimsiti","DF"},{"Kolasinac","DF"},{"Zappacosta","DF"},
            {"De Roon","MF"},{"Pasalic","MF"},{"Ederson","MF"},{"Lookman","FW"},{"Retegui","FW"},
            {"Samardzic","MF"},{"Bellanova","DF"},{"Cuadrado","MF"}});  // Koopmeiners OUT(→Juve)

        m.put("Roma", new String[][]{
            {"Svilar","GK"},{"Celik","DF"},{"Mancini","DF"},{"Ndicka","DF"},{"Angelino","DF"},
            {"Cristante","MF"},{"Paredes","MF"},{"Pellegrini","MF"},{"El Shaarawy","FW"},{"Dybala","FW"},
            {"Dovbyk","FW"},{"Baldanzi","FW"},{"Soulé","MF"}});  // Dovbyk 영입(Girona)

        m.put("Lazio", new String[][]{
            {"Provedel","GK"},{"Lazzari","DF"},{"Casale","DF"},{"Romagnoli","DF"},{"Marusic","DF"},
            {"Guendouzi","MF"},{"Cataldi","MF"},{"Dele-Bashiru","MF"},{"Isaksen","FW"},{"Zaccagni","FW"},
            {"Castellanos","FW"},{"Pedro","FW"},{"Noslin","FW"}});  // Immobile OUT(→Besiktas)

        m.put("Bologna", new String[][]{
            {"Skorupski","GK"},{"Posch","DF"},{"Lucumi","DF"},{"Beukema","DF"},{"Lykogiannis","DF"},
            {"Freuler","MF"},{"Ferguson","MF"},{"Fabbian","MF"},{"Orsolini","FW"},{"Ndoye","FW"},
            {"Castro","FW"},{"Odgaard","FW"},{"Urbanski","MF"}});

        m.put("Fiorentina", new String[][]{
            {"De Gea","GK"},{"Dodô","DF"},{"Milenkovic","DF"},{"Martinez Quarta","DF"},{"Biraghi","DF"},
            {"Mandragora","MF"},{"Amrabat","MF"},{"Arthur","MF"},{"Ikonè","FW"},{"Nico Gonzalez","FW"},
            {"Belotti","FW"},{"Kouame","FW"},{"Sottil","FW"}});  // De Gea 영입(FA)

        m.put("Torino", new String[][]{
            {"Milinkovic-Savic","GK"},{"Lazaro","DF"},{"Buongiorno","DF"},{"Rodriguez","DF"},{"Vojvoda","DF"},
            {"Ricci","MF"},{"Ilic","MF"},{"Tameze","MF"},{"Sanabria","FW"},{"Zapata","FW"},
            {"Pellegri","FW"},{"Karamoh","FW"},{"Seck","MF"}});

        m.put("Udinese", new String[][]{
            {"Okoye","GK"},{"Ebosele","DF"},{"Bijol","DF"},{"Perez","DF"},{"Zemura","DF"},
            {"Lovric","MF"},{"Walace","MF"},{"Samardzic","MF"},{"Pereyra","FW"},{"Thauvin","FW"},
            {"Lucca","FW"},{"Brenner","FW"},{"Success","FW"}});

        m.put("Cagliari", new String[][]{
            {"Scuffet","GK"},{"Zappa","DF"},{"Mina","DF"},{"Dossena","DF"},{"Augello","DF"},
            {"Deiola","MF"},{"Makoumbou","MF"},{"Nandez","MF"},{"Luvumbo","FW"},{"Viola","MF"},
            {"Lapadula","FW"},{"Gaetano","MF"},{"Petagna","FW"}});

        m.put("Lecce", new String[][]{
            {"Falcone","GK"},{"Gendrey","DF"},{"Baschirotto","DF"},{"Pongracic","DF"},{"Gallo","DF"},
            {"Blin","MF"},{"Ramadani","MF"},{"Gonzalez","MF"},{"Oudin","FW"},{"Banda","FW"},
            {"Krstovic","FW"},{"Almqvist","FW"},{"Dorgu","DF"}});

        m.put("Empoli", new String[][]{
            {"Caprile","GK"},{"Ebuehi","DF"},{"Ismajli","DF"},{"Luperto","DF"},{"Pezzella","DF"},
            {"Henderson","MF"},{"Maleh","MF"},{"Grassi","MF"},{"Cambiaghi","FW"},{"Cerri","FW"},
            {"Caputo","FW"},{"Shpendi","FW"},{"Haas","MF"}});

        m.put("Parma", new String[][]{
            {"Suzuki","GK"},{"Coulibaly","DF"},{"Balogh","DF"},{"Valeri","DF"},{"Del Prato","DF"},
            {"Estevez","MF"},{"Hernani","MF"},{"Sohm","MF"},{"Man","FW"},{"Bonny","FW"},
            {"Mihaila","FW"},{"Cancellieri","FW"},{"Bernabe","MF"}});  // 2425 승격

        m.put("Como", new String[][]{
            {"Audero","GK"},{"Goldaniga","DF"},{"Dossena","DF"},{"Kempf","DF"},{"Fabregas","MF"},
            {"Sergi Roberto","MF"},{"Nico Paz","MF"},{"Strefezza","FW"},{"Cutrone","FW"},{"Belotti","FW"},
            {"Da Cunha","FW"},{"Gabrielloni","FW"},{"Smolcic","DF"}});  // 2425 승격

        m.put("Venezia", new String[][]{
            {"Stankovic","GK"},{"Idzes","DF"},{"Svoboda","DF"},{"Haps","DF"},{"Candela","DF"},
            {"Busio","MF"},{"Tessmann","MF"},{"Lella","MF"},{"Oristanio","FW"},{"Pohjanpalo","FW"},
            {"Gytkjaer","FW"},{"Duncan","MF"},{"Ellertsson","FW"}});  // 2425 승격

        m.put("Genoa", new String[][]{
            {"Martinez","GK"},{"De Winter","DF"},{"Bani","DF"},{"Vasquez","DF"},{"Martin","DF"},
            {"Badelj","MF"},{"Malinovskyi","MF"},{"Frendrup","MF"},{"Gudmundsson","FW"},{"Ekuban","FW"},
            {"Retegui","FW"},{"Messias","FW"},{"Sabelli","DF"}});

        m.put("Monza", new String[][]{
            {"Di Gregorio","GK"},{"Izzo","DF"},{"Pablo Mari","DF"},{"Caldirola","DF"},{"Birindelli","DF"},
            {"Pessina","MF"},{"Bondo","MF"},{"Gagliardini","MF"},{"Colpani","FW"},{"Mota","FW"},
            {"Dany Mota","FW"},{"Petagna","FW"},{"Ciurria","MF"}});

        // ── LA LIGA 25/26 ──────────────────────────────────────────────
        m.put("Real Madrid", new String[][]{
            {"Courtois","GK"},{"Carvajal","DF"},{"Militao","DF"},{"Rudiger","DF"},{"Mendy","DF"},
            {"Tchouameni","MF"},{"Camavinga","MF"},{"Valverde","MF"},{"Rodrygo","FW"},{"Vinicius Jr","FW"},
            {"Bellingham","FW"},{"Mbappe","FW"},{"Trent Alexander-Arnold","MF"}});  // Mbappe·Trent 영입

        m.put("Barcelona", new String[][]{
            {"Szczesny","GK"},{"Kounde","DF"},{"Araujo","DF"},{"Inigo Martinez","DF"},{"Balde","DF"},
            {"Pedri","MF"},{"De Jong","MF"},{"Casado","MF"},{"Yamal","FW"},{"Raphinha","FW"},
            {"Lewandowski","FW"},{"Ferran Torres","FW"},{"Rashford","FW"}});  // Rashford 임대(Man Utd)

        m.put("Atletico Madrid", new String[][]{
            {"Oblak","GK"},{"Molina","DF"},{"Witsel","DF"},{"Gimenez","DF"},{"Lino","DF"},
            {"Koke","MF"},{"Gallagher","MF"},{"De Paul","MF"},{"Griezmann","FW"},{"Julian Alvarez","FW"},
            {"Sorloth","FW"},{"Correa","FW"},{"Riquelme","MF"}});  // Julian Alvarez·Gallagher 영입

        m.put("Athletic Bilbao", new String[][]{
            {"Agirrezabala","GK"},{"De Marcos","DF"},{"Yeray","DF"},{"Vivian","DF"},{"Berchiche","DF"},
            {"Vesga","MF"},{"Jauregizar","MF"},{"Herrera","MF"},{"Nico Williams","FW"},{"Iñaki Williams","FW"},
            {"Sancet","FW"},{"Berenguer","FW"},{"Zarraga","MF"}});

        m.put("Real Sociedad", new String[][]{
            {"Remiro","GK"},{"Aramburu","DF"},{"Le Normand","DF"},{"Zubeldia","DF"},{"Munoz","DF"},
            {"Zubimendi","MF"},{"Brais Mendez","MF"},{"Turrientes","MF"},{"Kubo","FW"},{"Barrenetxea","FW"},
            {"Oyarzabal","FW"},{"Cho Gue-sung","FW"},{"Sucic","MF"}});

        m.put("Villarreal", new String[][]{
            {"Rulli","GK"},{"Foyth","DF"},{"Albiol","DF"},{"Pedraza","DF"},{"Cardona","DF"},
            {"Parejo","MF"},{"Capoue","MF"},{"Baena","MF"},{"Ilias","FW"},{"Morales","FW"},
            {"Pepe","FW"},{"Sorloth","FW"},{"Comesana","MF"}});

        m.put("Girona", new String[][]{
            {"Gazzaniga","GK"},{"Arnau Martinez","DF"},{"Gutierrez","DF"},{"Juanpe","DF"},{"Miguel","DF"},
            {"Romeu","MF"},{"Couto","MF"},{"Aleix Garcia","MF"},{"Tsygankov","FW"},{"Bryan Gil","FW"},
            {"Stuani","FW"},{"Abel Ruiz","FW"},{"Miovski","FW"}});  // Dovbyk OUT(→Roma), Savinho OUT(→Man City)

        m.put("Sevilla", new String[][]{
            {"Nyland","GK"},{"Navas","DF"},{"Badé","DF"},{"Guimaraes","DF"},{"Pedrosa","DF"},
            {"Fernando","MF"},{"Gudelj","MF"},{"Sow","MF"},{"Suso","FW"},{"Lukebakio","FW"},
            {"Ramos","FW"},{"Juanlu","DF"},{"Marcao","DF"}});

        m.put("Real Betis", new String[][]{
            {"Rui Silva","GK"},{"Sabaly","DF"},{"Bartra","DF"},{"Pezzella","DF"},{"Miranda","DF"},
            {"Canales","MF"},{"Guardado","MF"},{"Fornals","MF"},{"Isco","FW"},{"Fekir","FW"},
            {"Juanmi","FW"},{"Ayoze","FW"},{"Rodri","MF"}});  // Fornals 영입(West Ham)

        m.put("Valencia", new String[][]{
            {"Mamardashvili","GK"},{"Correia","DF"},{"Mosquera","DF"},{"Diakhaby","DF"},{"Gaya","DF"},
            {"Guillamón","MF"},{"Almeida","MF"},{"Pepelu","MF"},{"Fran Perez","FW"},{"Duro","FW"},
            {"Hugo Duro","FW"},{"Diego Lopez","MF"},{"Poveda","FW"}});

        m.put("Osasuna", new String[][]{
            {"Herrera","GK"},{"Nacho Vidal","DF"},{"Unai Garcia","DF"},{"Catena","DF"},{"Cruz","DF"},
            {"Torró","MF"},{"Moncayola","MF"},{"Zubimendi","MF"},{"Budimir","FW"},{"Avila","FW"},
            {"Rubén García","FW"},{"Abde","FW"},{"Darko Brasanac","MF"}});

        m.put("Mallorca", new String[][]{
            {"Predrag Rajkovic","GK"},{"Maffeo","DF"},{"Valjent","DF"},{"Copete","DF"},{"Jaume Costa","DF"},
            {"Dani Rodriguez","MF"},{"Baba","MF"},{"Morlanes","MF"},{"Lee Kang-in","FW"},{"Muriqi","FW"},
            {"Abdón","FW"},{"Lago Junior","FW"},{"Samú Costa","MF"}});  // Lee Kang-in 잔류

        m.put("Celta Vigo", new String[][]{
            {"Marchesín","GK"},{"Manquillo","DF"},{"Aidoo","DF"},{"Starfelt","DF"},{"Jailson","DF"},
            {"Tapia","MF"},{"Beltrán","MF"},{"Douvikas","MF"},{"Bamba","FW"},{"Carles Perez","FW"},
            {"Aspas","FW"},{"Yokota","FW"},{"Mingueza","DF"}});

        m.put("Rayo Vallecano", new String[][]{
            {"Dimitrievski","GK"},{"Balliu","DF"},{"Lejeune","DF"},{"Catena","DF"},{"Fran Garcia","DF"},
            {"Comesana","MF"},{"Unai López","MF"},{"Oscar Valentín","MF"},{"Camello","FW"},{"De Frutos","FW"},
            {"Sergio Guardiola","FW"},{"Randy","FW"},{"Nteka","MF"}});

        m.put("Getafe", new String[][]{
            {"Soria","GK"},{"Damian","DF"},{"Djene","DF"},{"Alderete","DF"},{"Iglesias","DF"},
            {"Maksimovic","MF"},{"Arambarri","MF"},{"Milla","MF"},{"Borja Mayoral","FW"},{"Unal","FW"},
            {"Latasa","FW"},{"Berrocal","MF"},{"Juan Iglesias","DF"}});

        m.put("Alaves", new String[][]{
            {"Sivera","GK"},{"Tenaglia","DF"},{"Laguardia","DF"},{"Abqar","DF"},{"Duarte","DF"},
            {"Blanco","MF"},{"Benavídez","MF"},{"Zaniolo","MF"},{"Rioja","FW"},{"Guridi","FW"},
            {"Kike Garcia","FW"},{"Carlos Vicente","FW"},{"Toni Martinez","FW"}});

        // ── UCL 추가 팀 (타 리그) 25/26 ──────────────────────────────────
        m.put("PSG", new String[][]{
            {"Donnarumma","GK"},{"Hakimi","DF"},{"Marquinhos","DF"},{"Pacho","DF"},{"Nuno Mendes","DF"},
            {"Vitinha","MF"},{"Ruiz","MF"},{"Joao Neves","MF"},{"Dembele","FW"},{"Barcola","FW"},
            {"Kolo Muani","FW"},{"Asensio","FW"},{"Zaire-Emery","MF"}});  // Mbappe OUT, Joao Neves 영입

        m.put("Monaco", new String[][]{
            {"Majecki","GK"},{"Vanderson","DF"},{"Singo","DF"},{"Kehrer","DF"},{"Caio Henrique","DF"},
            {"Zakaria","MF"},{"Camara","MF"},{"Minamino","MF"},{"Ben Yedder","FW"},{"Golovin","FW"},
            {"Embolo","FW"},{"Akliouche","FW"},{"Diatta","FW"}});

        m.put("Brest", new String[][]{
            {"Bizot","GK"},{"Lala","DF"},{"Chardonnet","DF"},{"Coulibaly","DF"},{"Merlin","DF"},
            {"Magnetti","MF"},{"Fernandes","MF"},{"Del Castillo","MF"},{"Camara","FW"},{"Mama Balde","FW"},
            {"Ajorque","FW"},{"Pereira Lage","MF"},{"Le Cardinal","DF"}});

        m.put("Benfica", new String[][]{
            {"Trubin","GK"},{"Bah","DF"},{"Otamendi","DF"},{"Araujo","DF"},{"Carreras","DF"},
            {"Florentino","MF"},{"Kokcu","MF"},{"Aursnes","MF"},{"Neres","FW"},{"Di Maria","FW"},
            {"Arthur Cabral","FW"},{"Ristic","MF"},{"Beste","DF"}});  // Neres 이적 등

        m.put("Porto", new String[][]{
            {"Costa","GK"},{"Joao Mario","DF"},{"Pepe","DF"},{"Cardoso","DF"},{"Wendell","DF"},
            {"Uribe","MF"},{"Eustaquio","MF"},{"Varela","MF"},{"Galeno","FW"},{"Conceicao","FW"},
            {"Taremi","FW"},{"Pepê","FW"},{"Nico Gonzalez","MF"}});

        m.put("Sporting CP", new String[][]{
            {"Israel","GK"},{"Fresneda","DF"},{"Coates","DF"},{"Inacio","DF"},{"Nuno Santos","DF"},
            {"Morita","MF"},{"Hjulmand","MF"},{"Trincao","MF"},{"Edwards","FW"},{"Gyokeres","FW"},
            {"Paulinho","FW"},{"Quenda","FW"},{"Braganca","MF"}});  // Gyokeres 스타

        m.put("PSV Eindhoven", new String[][]{
            {"Benitez","GK"},{"Teze","DF"},{"Ramalho","DF"},{"Boscagli","DF"},{"Max","DF"},
            {"Tillman","MF"},{"Veerman","MF"},{"Schouten","MF"},{"Bakayoko","FW"},{"Saibari","FW"},
            {"De Jong","FW"},{"Pepi","FW"},{"Obispo","DF"}});

        m.put("Feyenoord", new String[][]{
            {"Bijlow","GK"},{"Geertruida","DF"},{"Trauner","DF"},{"Hancko","DF"},{"Hartman","DF"},
            {"Kokcu","MF"},{"Timber","MF"},{"Zerrouki","MF"},{"Paixao","FW"},{"Ueda","FW"},
            {"Santiago Gimenez","FW"},{"Ivanusec","FW"},{"Stengs","MF"}});

        m.put("Club Brugge", new String[][]{
            {"Mignolet","GK"},{"Seys","DF"},{"Mechele","DF"},{"Boyata","DF"},{"Meijer","DF"},
            {"Onyedika","MF"},{"Nielsen","MF"},{"Vanaken","MF"},{"Jutgla","FW"},{"Skov Olsen","FW"},
            {"Ferran Jutgla","FW"},{"Lang","FW"},{"Skoras","MF"}});

        m.put("Celtic", new String[][]{
            {"Hart","GK"},{"Ralston","DF"},{"Carter-Vickers","DF"},{"Starfelt","DF"},{"Taylor","DF"},
            {"McGregor","MF"},{"O'Riley","MF"},{"Hatate","MF"},{"Forrest","FW"},{"Palma","FW"},
            {"Kyogo","FW"},{"Maeda","FW"},{"Ideguchi","MF"}});

        m.put("Galatasaray", new String[][]{
            {"Muslera","GK"},{"Yedlin","DF"},{"Nelsson","DF"},{"Sanchez","DF"},{"Angelino","DF"},
            {"Seri","MF"},{"Torreira","MF"},{"Mertens","MF"},{"Ziyech","FW"},{"Icardi","FW"},
            {"Akturkoglu","FW"},{"Rashica","FW"},{"Tete","FW"}});

        m.put("RB Salzburg", new String[][]{
            {"Kohn","GK"},{"Dedic","DF"},{"Solet","DF"},{"Wober","DF"},{"Ulmer","DF"},
            {"Seiwald","MF"},{"Kjaergaard","MF"},{"Capaldo","MF"},{"Okafor","FW"},{"Sucic","FW"},
            {"Fernando","FW"},{"Adamu","FW"},{"Gloukh","MF"}});

        m.put("Shakhtar", new String[][]{
            {"Trubin","GK"},{"Konoplya","DF"},{"Bondar","DF"},{"Matviienko","DF"},{"Mykolenko","DF"},
            {"Stepanenko","MF"},{"Mudryk","MF"},{"Sudakov","MF"},{"Pedrinho","FW"},{"Fernando","FW"},
            {"Lassina Traore","FW"},{"Zubkov","FW"},{"Bondarenko","MF"}});

        m.put("Lille", new String[][]{
            {"Chevalier","GK"},{"Tiago Santos","DF"},{"Alexsandro","DF"},{"Diakite","DF"},{"Gudmundsson","DF"},
            {"Andre","MF"},{"Gomes","MF"},{"Cabella","MF"},{"Zhegrova","FW"},{"David","FW"},
            {"Yilmaz","FW"},{"Bayo","FW"},{"Haraldsson","MF"}});

        return m;
    }

    /**
     * python/data/rosters.json 을 읽어 선수 풀을 갱신한다.
     * 파일이 없으면 정적 빌드 풀을 그대로 사용.
     * JSON 구조: { "TeamName": [{"name":"..","position":"GK/DF/MF/FW"}, ...], ... }
     */
    /** FootballDataApiService에서 주기적으로 호출 — 로스터 재로딩 */
    public void reloadRosters() {
        loadRostersFromJson();
    }

    private void loadRostersFromJson() {
        Path rosterPath = Path.of(dataPath, "rosters.json");
        if (!Files.exists(rosterPath)) {
            log.info("rosters.json not found — using built-in player pools.");
            return;
        }
        try {
            JsonNode root = om.readTree(rosterPath.toFile());
            int loaded = 0;
            Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String rawTeam = entry.getKey();
                JsonNode playerArr = entry.getValue();
                if (!playerArr.isArray() || playerArr.size() == 0) continue;

                // ESPN 팀명 → 내부 팀명 정규화
                String team = TEAM_ALIASES.getOrDefault(rawTeam, rawTeam);

                List<String[]> pool = new ArrayList<>();
                for (JsonNode p : playerArr) {
                    String name = p.path("name").asText("").trim();
                    String pos  = p.path("position").asText("MF").trim();
                    if (!name.isEmpty()) {
                        pool.add(new String[]{name, pos});
                    }
                }
                if (!pool.isEmpty()) {
                    String[][] poolArr = pool.toArray(new String[0][]);
                    // alias 이름(Man City)과 원본 이름(Manchester City) 양쪽에 저장
                    players.put(team, poolArr);
                    if (!team.equals(rawTeam)) {
                        players.put(rawTeam, poolArr);
                    }
                    loaded++;
                }
            }
            log.info("Rosters loaded from JSON: {} teams updated.", loaded);
        } catch (Exception e) {
            log.warn("Failed to load rosters.json: {} — using built-in player pools.", e.getMessage());
        }
    }

    private static Map<String, String[]> buildVenues() {
        Map<String, String[]> m = new HashMap<>();
        m.put("Arsenal",      new String[]{"Emirates Stadium","London"});
        m.put("Man City",     new String[]{"Etihad Stadium","Manchester"});
        m.put("Liverpool",    new String[]{"Anfield","Liverpool"});
        m.put("Chelsea",      new String[]{"Stamford Bridge","London"});
        m.put("Man United",   new String[]{"Old Trafford","Manchester"});
        m.put("Tottenham",    new String[]{"Tottenham Hotspur Stadium","London"});
        m.put("Newcastle",    new String[]{"St. James' Park","Newcastle"});
        m.put("Aston Villa",  new String[]{"Villa Park","Birmingham"});
        m.put("Brighton",     new String[]{"Amex Stadium","Brighton"});
        m.put("West Ham",     new String[]{"London Stadium","London"});
        m.put("Crystal Palace",new String[]{"Selhurst Park","London"});
        m.put("Brentford",    new String[]{"Gtech Community Stadium","London"});
        m.put("Fulham",       new String[]{"Craven Cottage","London"});
        m.put("Wolves",       new String[]{"Molineux","Wolverhampton"});
        m.put("Everton",      new String[]{"Goodison Park","Liverpool"});
        m.put("Nottm Forest", new String[]{"City Ground","Nottingham"});
        m.put("Leicester",    new String[]{"King Power Stadium","Leicester"});
        m.put("Bayern Munich",new String[]{"Allianz Arena","Munich"});
        m.put("Borussia Dortmund",new String[]{"Signal Iduna Park","Dortmund"});
        m.put("Bayer Leverkusen",new String[]{"BayArena","Leverkusen"});
        m.put("RB Leipzig",   new String[]{"Red Bull Arena","Leipzig"});
        m.put("Eintracht Frankfurt",new String[]{"Deutsche Bank Park","Frankfurt"});
        m.put("Stuttgart",    new String[]{"MHPArena","Stuttgart"});
        m.put("Freiburg",     new String[]{"Europa-Park Stadion","Freiburg"});
        m.put("Wolfsburg",    new String[]{"Volkswagen Arena","Wolfsburg"});
        m.put("Inter Milan",  new String[]{"San Siro","Milan"});
        m.put("AC Milan",     new String[]{"San Siro","Milan"});
        m.put("Juventus",     new String[]{"Juventus Stadium","Turin"});
        m.put("Napoli",       new String[]{"Stadio Maradona","Naples"});
        m.put("Atalanta",     new String[]{"Gewiss Stadium","Bergamo"});
        m.put("Roma",         new String[]{"Olimpico","Rome"});
        m.put("Lazio",        new String[]{"Olimpico","Rome"});
        m.put("Bologna",      new String[]{"Renato Dall'Ara","Bologna"});
        m.put("Real Madrid",  new String[]{"Santiago Bernabeu","Madrid"});
        m.put("Barcelona",    new String[]{"Spotify Camp Nou","Barcelona"});
        m.put("Atletico Madrid",new String[]{"Civitas Metropolitano","Madrid"});
        m.put("Athletic Bilbao",new String[]{"San Mames","Bilbao"});
        m.put("Real Sociedad",new String[]{"Reale Arena","San Sebastian"});
        m.put("Girona",       new String[]{"Estadi Montilivi","Girona"});
        m.put("Villarreal",   new String[]{"Estadio de la Ceramica","Villarreal"});
        m.put("Sevilla",      new String[]{"Ramon Sanchez-Pizjuan","Seville"});
        return m;
    }
}
