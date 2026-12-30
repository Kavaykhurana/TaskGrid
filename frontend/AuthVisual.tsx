import { Zap, GitBranch, Mail, Database, Check } from "lucide-react";

export default function AuthVisual() {
  return (
    <svg className="diagram" viewBox="0 0 530 202" aria-hidden="true">
      <defs>
        <path
          id="route"
          d="M48 101H200Q225 101 225 76V67Q225 42 250 42H375Q400 42 400 67V76Q400 101 425 101H481"
        />
      </defs>
      <g fill="none" stroke="#89bc96" strokeWidth="2">
        <use href="#route" />
        <use href="#route" transform="translate(0 202) scale(1 -1)" />
        <use
          href="#route"
          className="signal"
          stroke="#beff8d"
          strokeWidth="4"
          strokeLinecap="round"
          strokeDasharray="24 540"
        />
      </g>
      {(
        [
          [46, 101, Zap, "#beff8d"],
          [158, 101, GitBranch, "#f5fff7"],
          [312, 42, Mail, "#fbe1d1"],
          [312, 160, Database, "#cde1f6"],
          [482, 101, Check, "#beff8d"],
        ] as const
      ).map(([x, y, Icon, color]) => (
        <g key={String(x) + y} transform={`translate(${x} ${y})`}>
          <rect
            x="-39"
            y="-39"
            width="78"
            height="78"
            rx="22"
            fill="#ffffff12"
            stroke="#ffffff35"
          />
          <rect
            x="-32"
            y="-32"
            width="64"
            height="64"
            rx="16"
            fill={String(color)}
          />
          <Icon x="-15" y="-15" size="30" stroke="#123e2c" />
        </g>
      ))}
    </svg>
  );
}
