import {
  createRootRoute,
  createRoute,
  createRouter,
  lazyRouteComponent,
  Outlet,
  parseSearchWith,
  redirect,
  stringifySearchWith,
} from '@tanstack/react-router';
import { SwipeTabsBack } from '@qubite/ui';
import { AppShell } from './app/AppShell';
import { backToPreviousApp, trackAppBack } from './app/app-history';
import { SECTIONS } from './app/data';
import { InboxProvider } from './app/inbox';
import { PlannerProvider } from './app/planner';
import { StoreProvider } from './app/store';
import { VoiceProvider } from './app/voice';
import { AuthLayout } from './auth/AuthLayout';
import { DevicePage } from './auth/Device';
import { LegalPage } from './auth/Legal';
import { LoginPage } from './auth/Login';
import { RequireAccount } from './auth/RequireAccount';
import { ForgotPage, ResetPasswordPage, VerifyEmailPage } from './auth/Mail';
import { RegisterPage } from './auth/Register';
import { ConsolePage } from './console/Console';
import { AccountSyncProvider } from './app/sync';
import { DesignPage } from './design/DesignPage';
import { MaintenanceGate } from './platform/Maintenance';
import { Landing } from './landing/Landing';
import { NotFound } from './NotFound';

const rootRoute = createRootRoute({
  // техработы (ACC-004): всем, кроме owner, — экран вместо сайта
  component: () => (
    <MaintenanceGate>
      <SwipeTabsBack value={backToPreviousApp}>
        <Outlet />
      </SwipeTabsBack>
    </MaintenanceGate>
  ),
  notFoundComponent: NotFound,
});

/** Лендинг для гостя (DS-007, по макету landing.html). */
const homeRoute = createRoute({
  getParentRoute: () => rootRoute,
  path: '/',
  component: Landing,
});

/** Параметры адреса — необязательные строки (письма, редиректы провайдеров). */
const optional =
  <K extends string>(...keys: K[]) =>
  (s: Record<string, unknown>) =>
    Object.fromEntries(keys.filter((k) => s[k] != null).map((k) => [k, String(s[k])])) as Partial<
      Record<K, string>
    >;

/**
 * Приложение: одна оболочка на все разделы (она не пересоздаётся при переходе,
 * поэтому шапка и подсветка перетекают). Сами разделы рисует оболочка по адресу.
 * Гостя разделы не пускают — сразу на вход (D-229).
 */
const appRoute = createRoute({
  getParentRoute: () => rootRoute,
  id: 'app',
  component: () => (
    <RequireAccount>
      <StoreProvider>
        <AccountSyncProvider>
          <InboxProvider>
            <VoiceProvider>
              <PlannerProvider>
                <AppShell />
              </PlannerProvider>
            </VoiceProvider>
          </InboxProvider>
        </AccountSyncProvider>
      </StoreProvider>
    </RequireAccount>
  ),
});
const sectionRoutes = [
  ...SECTIONS.map((s) =>
    createRoute({
      getParentRoute: () => appRoute,
      path: s.path,
      component: () => null,
      // «Английский» стал своим разделом (D-914): старые ссылки `/agent?tab=english…` ведут туда
      beforeLoad: ({ location }) => {
        if (s.id !== 'agent') return;
        const q = new URLSearchParams(location.searchStr);
        if (q.get('tab') !== 'english') return;
        q.delete('tab');
        const rest = q.toString();
        throw redirect({ href: `/english${rest ? `?${rest}` : ''}`, replace: true });
      },
    }),
  ),
  createRoute({
    getParentRoute: () => appRoute,
    path: '/english',
    component: () => null,
  }),
  // Пульт агентов (HAR-002, AOS-5): экран рисует оболочка, данные — только owner
  createRoute({
    getParentRoute: () => appRoute,
    path: '/pult',
    component: () => null,
  }),
  createRoute({
    getParentRoute: () => appRoute,
    path: '/docs/$id',
    component: () => null,
  }),
  // «Рисование» (INK-005): список и тетрадь рисует раздел по адресу
  createRoute({
    getParentRoute: () => appRoute,
    path: '/ink',
    component: () => null,
  }),
  createRoute({
    getParentRoute: () => appRoute,
    path: '/ink/$id',
    component: () => null,
  }),
  // «Диск» (DRIVE-001): папку, файл и общие списки рисует раздел по адресу
  createRoute({
    getParentRoute: () => appRoute,
    path: '/drive',
    component: () => null,
    validateSearch: optional('view', 'q'),
  }),
  createRoute({
    getParentRoute: () => appRoute,
    path: '/drive/$id',
    component: () => null,
  }),
  // «Фото» (Этап 4, D-1253): лента по дням, фильтры и пользовательские альбомы поверх Диска
  createRoute({
    getParentRoute: () => appRoute,
    path: '/photos',
    component: () => null,
    validateSearch: optional('filter', 'album', 'item'),
  }),
  // CAL-001b: экран и пункт навигации подключены в AppShell.
  createRoute({
    getParentRoute: () => appRoute,
    path: '/calendar',
    component: () => null,
  }),
  // страница проекта (PROJ-001): её рисует раздел Planner по адресу
  createRoute({
    getParentRoute: () => appRoute,
    path: '/planner/project/$id',
    component: () => null,
  }),
  // «Настройки → AI и бюджет» (AI-003): её рисует раздел Настройки по адресу
  createRoute({
    getParentRoute: () => appRoute,
    path: '/settings/ai',
    component: () => null,
  }),
  // Старый адрес аккаунта открывает вкладку Настроек в общей оболочке.
  createRoute({
    getParentRoute: () => appRoute,
    path: '/account',
    component: () => null,
    validateSearch: optional('linked'),
  }),
];

/**
 * Owner Console (ACC-003): `/console/<раздел>`. Гостя — на вход; не owner видит «Такой
 * страницы нет», как на любом неизвестном адресе.
 */
const consoleComponent = () => (
  <RequireAccount>
    <ConsolePage />
  </RequireAccount>
);
const consoleRoute = createRoute({
  getParentRoute: () => rootRoute,
  path: '/console',
  component: consoleComponent,
});
const consoleTabRoute = createRoute({
  getParentRoute: () => rootRoute,
  path: '/console/$tab',
  component: consoleComponent,
});

/** Витрина дизайн-системы «Частицы» (DS-001). */
const designRoute = createRoute({
  getParentRoute: () => rootRoute,
  path: '/design',
  component: DesignPage,
});

/**
 * Лаборатория редактора (DOC-001): два прототипа, А (Tiptap) и Б (Lexical). Только по
 * прямой ссылке и с витрины; грузится отдельным куском, сайт от неё не тяжелеет.
 */
const labEditorRoute = createRoute({
  getParentRoute: () => rootRoute,
  path: '/lab/editor',
  component: lazyRouteComponent(() => import('./lab/EditorLab'), 'EditorLab'),
});

/** Тетрадь «Рисования», открытая по ссылке (INK-011): вход не нужен, ничего лишнего вокруг. */
const sharedInkRoute = createRoute({
  getParentRoute: () => rootRoute,
  path: '/r/$token',
  component: lazyRouteComponent(() => import('./ink-link/SharedInk'), 'SharedInk'),
});

/** Файл или папка «Диска», открытые по ссылке (DRIVE-001): вход не нужен. */
const sharedDriveRoute = createRoute({
  getParentRoute: () => rootRoute,
  path: '/d/$token',
  component: lazyRouteComponent(() => import('./drive-link/SharedDrive'), 'SharedDrive'),
  validateSearch: optional('folder', 'file'),
});

/**
 * Qubite Auth (AUTH-005, D-034): одна рамка на вход, регистрацию, письма,
 * «разрешить вход приложению» и юридические страницы. В production это поддомен
 * `auth.` — тот же сайт, те же адреса; адреса совпадают с теми, что сервер пишет
 * в письмах и редиректах (`/auth?error=`, `/register?invite=`, `/verify-email?token=` …).
 */
const authRoute = createRoute({
  getParentRoute: () => rootRoute,
  id: 'auth',
  component: AuthLayout,
});
const authRoutes = [
  createRoute({
    getParentRoute: () => authRoute,
    path: '/auth',
    component: LoginPage,
    validateSearch: optional('email', 'error', 'provider', 'return_to'),
  }),
  createRoute({
    getParentRoute: () => authRoute,
    path: '/register',
    component: RegisterPage,
    validateSearch: optional('invite'),
  }),
  createRoute({
    getParentRoute: () => authRoute,
    path: '/verify-email',
    component: VerifyEmailPage,
    validateSearch: optional('email', 'token', 'sent'),
  }),
  createRoute({
    getParentRoute: () => authRoute,
    path: '/forgot',
    component: ForgotPage,
    validateSearch: optional('email'),
  }),
  createRoute({
    getParentRoute: () => authRoute,
    path: '/reset-password',
    component: ResetPasswordPage,
    validateSearch: optional('email', 'token', 'sent'),
  }),
  createRoute({ getParentRoute: () => authRoute, path: '/auth/device', component: DevicePage }),
  createRoute({ getParentRoute: () => authRoute, path: '/legal/$doc', component: LegalPage }),
];

export const router = createRouter({
  routeTree: rootRoute.addChildren([
    homeRoute,
    appRoute.addChildren(sectionRoutes),
    authRoute.addChildren(authRoutes),
    designRoute,
    labEditorRoute,
    sharedInkRoute,
    sharedDriveRoute,
    consoleRoute,
    consoleTabRoute,
  ]),
  // параметры адреса — всегда строки: код «012345» и токен из письма не превращаются в числа
  parseSearch: parseSearchWith((v) => v),
  stringifySearch: stringifySearchWith(JSON.stringify),
});

trackAppBack(router.history, (path) =>
  router
    .matchRoutes(path)
    .some(
      ({ routeId }) =>
        routeId === appRoute.id || routeId === consoleRoute.id || routeId === consoleTabRoute.id,
    ),
);

declare module '@tanstack/react-router' {
  interface Register {
    router: typeof router;
  }
}
