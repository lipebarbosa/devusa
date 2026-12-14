import type { Product, Order, OrderStatus } from './types';

const API_HOST = import.meta.env.VITE_API_URL ? String(import.meta.env.VITE_API_URL).replace(/\/$/, '') : '';
const API_BASE = `${API_HOST}/api/v1`;

export const api = {
  async getProducts(): Promise<Product[] | null> {
    try {
      const res = await fetch(`${API_BASE}/catalog/products`);
      if (!res.ok) return null;
      return await res.json();
    } catch {
      return null;
    }
  },

  async seedDemoData(): Promise<boolean> {
    try {
      const res = await fetch(`${API_BASE}/catalog/seed`, { method: 'POST' });
      return res.ok;
    } catch {
      return false;
    }
  },

  async checkout(payload: {
    customerName: string;
    customerEmail: string;
    idempotencyKey?: string;
    items: { variantId: string; quantity: number }[];
  }): Promise<Order | null> {
    try {
      const { idempotencyKey, ...body } = payload;
      const key = idempotencyKey || (typeof crypto !== 'undefined' && crypto.randomUUID
        ? crypto.randomUUID()
        : `idemp-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`);
      const res = await fetch(`${API_BASE}/orders/checkout`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'Idempotency-Key': key
        },
        body: JSON.stringify(body)
      });
      if (!res.ok) return null;
      return await res.json();
    } catch {
      return null;
    }
  },

  async transitionOrder(orderId: string, nextStatus: OrderStatus): Promise<Order | null> {
    try {
      const res = await fetch(`${API_BASE}/orders/${orderId}/transition`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ nextStatus })
      });
      if (!res.ok) return null;
      return await res.json();
    } catch {
      return null;
    }
  }
};
