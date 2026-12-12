import { ReactNode, useState } from 'react';

export default function QueueSection({ title, count, collapsibleId, children }: {
  title: string
  count: number
  collapsibleId?: string
  children: () => ReactNode
}) {
  const [collapsed, setCollapsed] = useState(() => !!collapsibleId && localStorage.getItem(`${collapsibleId}-collapsed`) === 'true');

  if (count === 0 && !collapsibleId) {
    return null;
  }

  const heading = `${title} (${count})`;
  return (
    <>
      <h2>
        {collapsibleId
          ? (
              <button
                type="button"
                className="balloon-list-toggle"
                aria-expanded={!collapsed}
                aria-controls={collapsibleId}
                onClick={() => {
                  setCollapsed(!collapsed);
                  localStorage.setItem(`${collapsibleId}-collapsed`, String(!collapsed));
                }}
              >
                {heading}
              </button>
            )
          : heading}
      </h2>
      <div id={collapsibleId} className="balloon-list" hidden={collapsed}>
        {!collapsed && children()}
      </div>
    </>
  );
}
