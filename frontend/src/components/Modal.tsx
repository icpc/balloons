import { ReactNode, useEffect, useRef } from 'react';
import { useTranslation } from 'react-i18next';

export default function Modal({ title, onClose, children, className }: {
  title: string
  onClose: () => void
  children: ReactNode
  className?: string
}) {
  const { t } = useTranslation();
  const ref = useRef<HTMLDialogElement>(null);

  useEffect(() => {
    if (!ref.current?.open) ref.current?.showModal();
  }, []);

  return (
    <dialog ref={ref} className={className} aria-label={title} onClose={onClose} onClick={(e) => { if (e.target === e.currentTarget) onClose(); }}>
      <div className="dialog-body">
        <h2>{title}</h2>
        {children}
        {/* Last in DOM so that the first field gets the initial focus */}
        <button type="button" className="dialog-close" aria-label={t('common.close')} onClick={onClose}>×</button>
      </div>
    </dialog>
  );
}
