import { memo } from 'react';
import QueueSection from './QueueSection';
import { Balloon, Contest, Problem, Team } from '../types';
import ProblemBox from './ProblemBox';
import { useContestMaps } from '../hooks/useContestMaps';

const defaultProblem = (problemId: string): Problem => ({
  id: problemId,
  alias: problemId,
  name: problemId,
  color: null,
});

const BalloonRow = memo(({ balloon, problem, team, actions }: {
  balloon: Balloon
  problem?: Problem
  team?: Team
  actions: (balloon: Balloon) => React.ReactNode
}) => (
  <div className="balloon-row">
    <ProblemBox problem={problem ?? defaultProblem(balloon.problemId)} />
    {balloon.isFTS ? <span className="fts">★</span> : <span></span>}
    <span className="team-place">{team?.displayName ?? balloon.teamId}</span>
    <div className="actions">{actions(balloon)}</div>
    <span className="team-name">
      {team?.hall && (
        <strong>
          {team.hall}
          {' '}
          ·
          {' '}
        </strong>
      )}
      {team?.fullName ?? balloon.teamId}
    </span>
  </div>
));
BalloonRow.displayName = 'BalloonRow';

const BalloonList = ({ title, balloons, contest, actions, collapsibleId }: {
  title: string
  balloons: Balloon[]
  contest: Contest
  actions: (balloon: Balloon) => React.ReactNode
  collapsibleId?: string
}) => {
  const { problemsMap, teamMap } = useContestMaps(contest);
  return (
    <QueueSection title={title} count={balloons.length} collapsibleId={collapsibleId}>
      {() => balloons.map(balloon => (
        <BalloonRow
          key={balloon.runId}
          balloon={balloon}
          problem={problemsMap[balloon.problemId]}
          team={teamMap[balloon.teamId]}
          actions={actions}
        />
      ))}
    </QueueSection>
  );
};

export default BalloonList;
