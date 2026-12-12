import { Navigate } from 'react-router-dom';
import { InfoHolder } from '../types';
import { GlobalError } from '../components/GlobalError';
import { useCallback, useMemo, useState } from 'react';
import BatchPanel from '../components/BatchPanel';
import ProblemList from '../components/ProblemList';
import BalloonList from '../components/BalloonList';
import { useSelector } from 'react-redux';
import { RootState } from '../store/store';
import { useWebSocket } from '../contexts/WebSocketContext';
import { useFilteredBalloons } from '../hooks/useFilteredBalloons';
import { useTranslation } from 'react-i18next';
import { useContestMaps } from '../hooks/useContestMaps';
import { Balloon, Command, Team } from '../types';

function teamId(balloon: Balloon, teamMap: Record<string, Team>): string {
  return teamMap[balloon.teamId]?.displayName ?? balloon.teamId;
}

const BalloonsView = ({ infoHolder }: { infoHolder: InfoHolder }) => {
  const { t } = useTranslation();
  const ws = useWebSocket();
  const contest = useSelector((state: RootState) => state.contest);
  const selectedHall = useSelector((state: RootState) => state.hall.selectedHall);
  const balloons = useSelector((state: RootState) => state.balloons.items);
  const filteredBalloons = useFilteredBalloons();
  const { teamMap, problemsMap } = useContestMaps(contest);
  const [reportingLoss, setReportingLoss] = useState(false);
  const [lossError, setLossError] = useState('');

  const myBalloons = useMemo(() => {
    return balloons
      .filter(balloon => balloon.takenBy === infoHolder.info.login && !balloon.delivered)
      .sort((a, b) => teamId(a, teamMap).localeCompare(teamId(b, teamMap)));
  }, [balloons, infoHolder.info.login, teamMap]);

  const { regular, firstToSolve } = useMemo(() => {
    const regular: Balloon[] = [];
    const firstToSolve: Balloon[] = [];
    for (const balloon of filteredBalloons) {
      if (balloon.takenBy !== null || balloon.delivered) continue;
      (balloon.isFTS ? firstToSolve : regular).push(balloon);
    }
    return { regular, firstToSolve };
  }, [filteredBalloons]);

  const takenBalloons = useMemo(() => {
    return filteredBalloons.filter(balloon => balloon.takenBy !== null && !balloon.delivered);
  }, [filteredBalloons]);

  const send = useCallback((type: Command['type'], runId: string) => {
    ws?.send(JSON.stringify({ type, runId }));
  }, [ws]);

  const reportLoss = useCallback(async (balloon: Balloon) => {
    const { runId, pickupId } = balloon;
    if (!pickupId || reportingLoss || !infoHolder.token || ws?.readyState !== WebSocket.OPEN) return;
    if (!window.confirm(t('balloons.confirmLoss', {
      place: teamId(balloon, teamMap),
      problem: problemsMap[balloon.problemId]?.alias ?? balloon.problemId,
    }))) return;

    setReportingLoss(true);
    setLossError('');
    try {
      const response = await fetch('/api/balloons/loss', {
        method: 'POST',
        headers: { 'Authorization': `Bearer ${infoHolder.token}`, 'Content-Type': 'application/json' },
        body: JSON.stringify({ runId, pickupId }),
      });
      if (response.status === 409) setLossError(t('balloons.lossConflict'));
      else if (response.status !== 204) setLossError(t('balloons.lossFailed'));
    } catch {
      setLossError(t('balloons.lossFailed'));
    } finally {
      setReportingLoss(false);
    }
  }, [infoHolder.token, problemsMap, reportingLoss, t, teamMap, ws]);

  const myActions = useCallback((balloon: Balloon) => (
    <>
      <a onClick={() => send('deliverBalloon', balloon.runId)}>{t('balloons.actions.done')}</a>
      <a onClick={() => send('dropBalloon', balloon.runId)}>{t('balloons.actions.drop')}</a>
      {!!balloon.pickupId && !balloon.isFTS && (
        <button
          className="balloon-loss"
          disabled={reportingLoss || ws?.readyState !== WebSocket.OPEN}
          onClick={() => void reportLoss(balloon)}
        >
          {t('balloons.actions.loss')}
        </button>
      )}
    </>
  ), [reportLoss, reportingLoss, send, t, ws]);

  const queuedActions = useCallback((balloon: Balloon) => (
    <a onClick={() => send('takeBalloon', balloon.runId)}>{t('balloons.actions.take')}</a>
  ), [send, t]);

  const takenActions = useCallback((balloon: Balloon) => (
    <span>
      {t('balloons.carriedBy')}
      {balloon.takenBy}
    </span>
  ), [t]);

  return (
    <main className="balloons-main active-balloons">
      <h2 className="sr-only">{t('balloons.title')}</h2>
      <div className="contest-name"><strong>{contest.name}</strong></div>
      {selectedHall && <BatchPanel key={selectedHall} hall={selectedHall} contest={contest} infoHolder={infoHolder} />}
      <ProblemList contest={contest} balloons={filteredBalloons} />
      {lossError && <p role="alert" className="form-error">{lossError}</p>}
      <BalloonList
        title={t('balloons.youCarry')}
        balloons={myBalloons}
        contest={contest}
        actions={myActions}
      />
      <BalloonList
        title={t('balloons.firstToSolve')}
        collapsibleId="first-to-solve-balloons"
        balloons={firstToSolve}
        contest={contest}
        actions={queuedActions}
      />
      <BalloonList
        title={t('balloons.available')}
        collapsibleId="available-balloons"
        balloons={regular}
        contest={contest}
        actions={queuedActions}
      />
      <BalloonList
        title={t('balloons.inProgress')}
        balloons={takenBalloons}
        contest={contest}
        actions={takenActions}
      />
    </main>
  );
};

const ActiveBalloons = ({ infoHolder }: { infoHolder: InfoHolder }) => {
  const { t } = useTranslation();

  if (!infoHolder.info.login) {
    return <Navigate to="/login" />;
  }

  if (!infoHolder.info.canAccess) {
    return (
      <GlobalError
        title={t('errors.noAccess')}
        message={t('errors.contactAdmin')}
      />
    );
  }

  return <BalloonsView infoHolder={infoHolder} />;
};

export default ActiveBalloons;
